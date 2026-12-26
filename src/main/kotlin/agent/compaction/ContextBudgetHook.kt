package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.PreStepDecision
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.StepCompletion
import ink.chyk.edelweiss.agent.StepDecision
import ink.chyk.edelweiss.agent.TokenEstimator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

/** 模型物理窗口的安全使用比例；留出 20% 给本地估算误差和模型输出。 */
internal const val SAFE_CONTEXT_WINDOW_RATIO = 0.8

/** 根据模型物理窗口计算安全输入上限；前置阻塞压缩与超窗掐头裁剪共用这把尺子。 */
internal fun safeContextWindow(contextWindowTokens: Long): Long =
    (contextWindowTokens * SAFE_CONTEXT_WINDOW_RATIO).toLong().coerceAtLeast(1L)

/** 上下文用满的现场：此刻的体积和模型的窗口，用来在日志里说清为什么拆。 */
data class ContextOverflow(
    val estimatedTokens: Long,
    val contextWindowTokens: Long,
)

/** 一份上下文落在哪一档。 */
sealed interface CompactionDecision {
    /** 还很宽裕，不必动它。 */
    data object WithinBudget : CompactionDecision

    /** 到了压缩水位，可以压一次腾空间。 */
    data object Compact : CompactionDecision

    /** 已经超过模型窗口，而这个 agent 没有压缩策略，历史该丢掉了。 */
    data class Overflow(val estimatedTokens: Long, val contextWindowTokens: Long) : CompactionDecision
}

/**
 * 判断上下文占用落在哪一档。
 *
 * [compactAt] 是触发压缩的水位，为 null 表示这个 agent 没有压缩策略。两类 agent 走的是互斥的两条判断：
 *
 * - 有压缩策略的，超过 [compactAt] 就去压，永远不会用满。
 * - 没有压缩策略的，历史本来就没有保留价值，超过 [window] 就用满、该丢掉了。
 */
fun decideContextBudget(estimatedTokens: Long, compactAt: Long?, window: Long?): CompactionDecision = when {
    compactAt != null ->
        if (estimatedTokens > compactAt) CompactionDecision.Compact else CompactionDecision.WithinBudget

    window != null && estimatedTokens > window ->
        CompactionDecision.Overflow(estimatedTokens, window)

    else -> CompactionDecision.WithinBudget
}

/**
 * 在发请求前和 step 落盘后按上下文占用决定接下来怎么办。
 *
 * 两条线各司其职：
 * - 日常水位（`maxContextTokens`）：每个 step 落盘后估算超标就把压缩派发到 [backgroundScope] 后台执行，
 *   本次运行不等它，下一个 step 照常发请求；只有估算已经超过模型安全窗口（[safeContextWindow]）时才等它跑完。
 * - 物理窗口红线（`safeContextWindow(contextWindowTokens)`）：每次取完快照、发模型请求前先检查一次；
 *   长期离线或停机重启导致首轮就超过安全窗口时，先同步等压缩完成再刷新快照发请求，避免直接把超窗上下文送给提供商。
 *
 * 没有压缩策略的 agent 超过模型窗口时通知 [onOverflow] 并停下，交给外层摘除这个 agent。
 *
 * 同一时间只有一个压缩任务，由 [ContextCompactor.compactionJob] 保证；
 * 压缩失败后本次运行剩下的 step 不再发起压缩，等下一轮运行开始时重新判断。
 */
class ContextBudgetHook(
    private val compactor: ContextCompactor?,
    private val contextWindowTokens: Long?,
    private val toolsTokens: Long = 0L,
    private val backgroundScope: CoroutineScope,
    private val onOverflow: (ContextOverflow) -> Unit,
) : AgentHook {
    private val safeWindowTokens: Long? = contextWindowTokens?.let(::safeContextWindow)

    @Volatile
    private var failedInThisRun = false

    override fun onRunStart(reasons: List<RunTrigger>) {
        failedInThisRun = false
    }

    override suspend fun beforeStep(snapshot: AgentContext.Snapshot): PreStepDecision {
        val window = contextWindowTokens ?: return PreStepDecision.Proceed
        val estimated = snapshot.estimatedTokens + toolsTokens
        if (compactor == null) {
            if (estimated > window) {
                onOverflow(ContextOverflow(estimated, window))
                return PreStepDecision.Stop
            }
            return PreStepDecision.Proceed
        }

        val safeWindow = requireNotNull(safeWindowTokens)
        if (estimated <= safeWindow) return PreStepDecision.Proceed
        if (failedInThisRun) return PreStepDecision.Stop

        return when (compactionJob().await()) {
            CompactionOutcome.Compacted -> PreStepDecision.RefreshSnapshot
            CompactionOutcome.NothingToCompact -> PreStepDecision.Proceed
            CompactionOutcome.Failed -> {
                failedInThisRun = true
                PreStepDecision.Stop
            }
        }
    }

    override suspend fun onStepComplete(completion: StepCompletion): StepDecision {
        // 模型报过输入 token 就以它为准（已含工具 schema），再加上这个 step 刚产生的内容；
        // 报错或用量缺失时退回快照估算并补上工具 schema。
        val estimated = completion.usage.inputTokens.takeIf { it > 0L }
            ?.plus(TokenEstimator.estimateEntry(completion.step))
            ?: (completion.snapshot.estimatedTokens + toolsTokens)

        return when (val decision = decideContextBudget(estimated, compactor?.maxContextTokens, contextWindowTokens)) {
            CompactionDecision.WithinBudget -> StepDecision.Continue

            CompactionDecision.Compact -> {
                if (failedInThisRun) return StepDecision.Continue
                val job = compactionJob()
                if (safeWindowTokens != null && estimated > safeWindowTokens) {
                    job.await()
                }
                StepDecision.Continue
            }

            is CompactionDecision.Overflow -> {
                onOverflow(ContextOverflow(decision.estimatedTokens, decision.contextWindowTokens))
                StepDecision.Stop
            }
        }
    }

    /** 拿到正在进行的压缩任务，没有就起一个；任务失败时记下来，本次运行剩下的 step 不再发起。 */
    private suspend fun compactionJob(): Deferred<CompactionOutcome> =
        requireNotNull(compactor).compactionJob(backgroundScope) { outcome ->
            if (outcome == CompactionOutcome.Failed) failedInThisRun = true
        }
}
