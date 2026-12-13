package ink.chyk.edelweiss.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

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
 * - 有压缩策略的，超过 [compactAt] 就去压，永远不会用满。压不下来也只能带着超限的上下文发请求，
 *   由提供商自己拒绝。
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
 * 每个 step 落盘后按上下文占用决定接下来怎么办。
 *
 * 有压缩策略的 agent 只会得到「继续」或「压一次」，压不下来也不会被拆；没有压缩策略的
 * 才会在超过模型窗口时用满，通知 [onOverflow] 之后停下，交给外层摘除这个 agent。
 *
 * 压缩本身派发到 [backgroundScope] 后台执行，本次运行不等它，下一个 step 照常发请求。
 * 只有估算已经超过模型窗口时才等它跑完，否则下一个请求会被提供商拒掉。
 * 压缩完成后的游标替换由 [AgentContext.applyCompaction] 和 [AgentContext.snapshot] 互斥，
 * 运行中的 step 看到的要么是替换前的上下文，要么是替换后的。
 *
 * 同一时间只有一个压缩任务，由 [ContextCompactor.compactionJob] 保证：上一个还没跑完时再触发就直接跳过。
 * 压缩失败后本次运行剩下的 step 不再发起压缩：每一步都连续重试容易触发某些提供商的风控。
 * 下一轮运行开始时重新判断。
 */
class ContextBudgetHook(
    private val compactor: ContextCompactor?,
    private val contextWindowTokens: Long?,
    private val backgroundScope: CoroutineScope,
    private val onOverflow: (ContextOverflow) -> Unit,
) : AgentHook {
    @Volatile
    private var failedInThisRun = false

    override fun onRunStart() {
        failedInThisRun = false
    }

    override suspend fun onStepComplete(completion: StepCompletion): StepDecision {
        // 模型报过输入 token 就以它为准，再加上这个 step 刚产生、还没被下一次请求覆盖的内容；
        // 报错或用量缺失时退回快照的估算值。
        val estimated = completion.usage.inputTokens.takeIf { it > 0L }
            ?.plus(TokenEstimator.estimateEntry(completion.step))
            ?: completion.snapshot.estimatedTokens

        return when (val decision = decideContextBudget(estimated, compactor?.maxContextTokens, contextWindowTokens)) {
            CompactionDecision.WithinBudget -> StepDecision.Continue

            CompactionDecision.Compact -> {
                if (failedInThisRun) return StepDecision.Continue
                val job = compactionJob()
                if (contextWindowTokens != null && estimated > contextWindowTokens) {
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
