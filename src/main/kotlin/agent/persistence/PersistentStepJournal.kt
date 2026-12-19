package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepJournal
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Instant

/**
 * 持久化到数据库的 step journal。
 *
 * 持久化顺序是「先写盘、再写内存」：内存里出现的 step 一定已经在盘上，
 * 所以运行期读取只读内存，冷启动时从盘重建内存即可。
 *
 * PENDING step 在工具执行前就已经有一行记录；工具结果补全后更新为 COMPLETED。
 * 这样即使工具执行期间进程崩溃，也能从盘上看到“模型当时返回了什么、还没有结果”。
 *
 * TODO(PENDING 恢复): 恢复时目前只把 PENDING 留在 pending 列表里，还没有按工具类型
 * 回填失败结果或重跑。等 AgentTool 带上恢复策略后再实现；在此之前 PENDING 不参与上下文组装。
 */
class PersistentStepJournal(
    override val agentId: String,
    private val repository: AgentStepRepository,
) : StepJournal {
    private val completed = mutableListOf<AgentStep>()
    private val pending = mutableListOf<AgentStep>()

    /** 从统一切点之后恢复已完成和待处理的 step。 */
    override suspend fun restore(cutoffSeq: Long) {
        val rows = repository.load(agentId, cutoffSeq)
        completed.clear()
        pending.clear()
        rows.filterTo(completed) { it.status == StepStatus.COMPLETED }
        rows.filterTo(pending) { it.status == StepStatus.PENDING }
    }

    override fun entries(): List<AgentStep> = completed.toList()

    override suspend fun pendingSteps(): List<AgentStep> = pending.toList()

    /**
     * 插入 PENDING step，返回带数据库 ID 的记录。
     *
     * 写盘成功后才放进内存，保证内存视图不会领先于盘。
     */
    override suspend fun begin(
        seq: Long,
        stepStartedAt: Instant,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep {
        val step = AgentStep(
            seq = seq,
            agentId = agentId,
            stepStartedAt = stepStartedAt,
            committedAt = null,
            status = StepStatus.PENDING,
            entries = listOf(StepEntry.Assistant(assistant)),
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            modelName = modelName,
        )
        val stored = step.copy(id = repository.insertPending(step))
        pending += stored
        return stored
    }

    /**
     * 补齐工具结果并标记完成。
     *
     * 先更新盘；盘写失败时内存仍保留 PENDING，下一次 run 可以走恢复流程。
     */
    override suspend fun complete(
        step: AgentStep,
        toolResults: List<StepEntry.ToolResult>,
        committedAt: Instant,
    ): AgentStep {
        val completedStep = step.copy(
            committedAt = committedAt,
            status = StepStatus.COMPLETED,
            entries = step.entries + toolResults,
        )
        repository.complete(completedStep)
        pending.removeAll { it.id == step.id }
        completed += completedStep
        return completedStep
    }

    /** 放弃一个尚未完成的 step；盘上保留 ABORTED 记录用于审计。 */
    override suspend fun abort(step: AgentStep, committedAt: Instant) {
        repository.abort(step.id, committedAt)
        pending.removeAll { it.id == step.id }
    }

    override fun compact(cutoffSeq: Long) {
        completed.removeAll { it.seq <= cutoffSeq }
    }
}
