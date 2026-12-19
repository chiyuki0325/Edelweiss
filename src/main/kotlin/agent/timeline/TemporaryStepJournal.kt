package ink.chyk.edelweiss.agent.timeline

import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Instant

/**
 * 纯内存的临时 step journal，不落盘，也不从数据库恢复。
 *
 * 供媒体识别等临时 agent 使用：存活期间的 step 仍正常参与上下文归并，
 * agent 被关闭、LRU 淘汰或进程重启后随之释放。
 */
class TemporaryStepJournal(
    override val agentId: String,
) : StepJournal {
    private val completed = mutableListOf<AgentStep>()
    private val pending = mutableListOf<AgentStep>()
    private var nextId = 1L

    override suspend fun restore(cutoffSeq: Long) = Unit

    override fun entries(): List<AgentStep> = completed.toList()

    override suspend fun pendingSteps(): List<AgentStep> = pending.toList()

    override suspend fun begin(
        seq: Long,
        stepStartedAt: Instant,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep {
        val stored = AgentStep(
            id = nextId++,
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
        pending += stored
        return stored
    }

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
        pending.removeAll { it.id == step.id }
        completed += completedStep
        return completedStep
    }

    override suspend fun abort(step: AgentStep, committedAt: Instant) {
        pending.removeAll { it.id == step.id }
    }

    override fun compact(cutoffSeq: Long) {
        completed.removeAll { it.seq <= cutoffSeq }
    }
}
