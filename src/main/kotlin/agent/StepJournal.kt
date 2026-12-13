package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Instant

/**
 * 一个 [AgentLoop] 的内部世界：记录已完成的 step 和进行中的 step。
 *
 * 聊天等长期 agent 使用 [PersistentStepJournal] 持久化到数据库；
 * 媒体识别等临时 agent 使用 [TemporaryStepJournal] 仅保存在内存中。
 */
interface StepJournal {
    val agentId: String

    /** 冷启动时恢复历史记录；纯内存实现为空操作，重复调用幂等。 */
    suspend fun restore()

    /** 当前可参与上下文组装的 step，按 stepStartedAt、ID 升序。 */
    suspend fun completedSteps(): List<AgentStep>

    /** 供后续恢复逻辑使用；当前不参与上下文组装。 */
    suspend fun pendingSteps(): List<AgentStep>

    /** 工具执行前记录一条 PENDING step，返回带 ID 的记录。 */
    suspend fun begin(
        stepStartedAt: Instant,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep

    /** 补齐工具结果并把 step 标记为 COMPLETED。 */
    suspend fun complete(
        step: AgentStep,
        toolResults: List<StepEntry.ToolResult>,
        committedAt: Instant,
    ): AgentStep

    /** 放弃一个尚未完成的 step。 */
    suspend fun abort(step: AgentStep, committedAt: Instant)

    /** 压缩完成后推进内存游标，丢弃已折叠进 summary 的旧 step（id <= [cutoffStepId]）。 */
    suspend fun advanceCursor(cutoffStepId: Long)
}

internal val STEP_ORDER: Comparator<AgentStep> =
    compareBy<AgentStep> { it.stepStartedAt }.thenBy { it.id }
