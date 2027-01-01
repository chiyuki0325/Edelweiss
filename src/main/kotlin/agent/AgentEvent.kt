package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.ActiveBackgroundTask
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.LlmResult

/** [Agent.addEventListener] 只读监听的运行事件。一次 step 的重试共用 seq，attempt 从 0 开始。 */
sealed interface AgentEvent {
    data class RunStarted(val reasons: List<RunTrigger>, val runId: String) : AgentEvent
    data class RunEnded(
        val reason: RunEndReason,
        val error: String?,
        val runId: String,
    ) : AgentEvent

    data class RequestStarted(val request: AgentRequest, val model: String) : AgentEvent
    data class RequestDelta(val seq: Long, val attempt: Int, val delta: LlmEvent) : AgentEvent
    data class RequestCompleted(
        val seq: Long, val attempt: Int, val result: LlmResult, val durationMs: Long,
        val cacheUsage: AgentCacheUsage,
    ) : AgentEvent
    data class RequestFailed(
        val seq: Long, val attempt: Int, val error: String, val durationMs: Long, val cancelled: Boolean,
    ) : AgentEvent
    data class RequestRetried(val runId: String, val seq: Long, val attempt: Int, val aborted: Boolean) : AgentEvent

    /** 通过校验、取得执行名额后才发出。后台工具跑完时，原来的 step 可能早已结束。 */
    data class ToolCallStarted(val seq: Long, val call: ResponseItem.FunctionCall) : AgentEvent {
        val toolName get() = call.name
        val callId get() = call.callId
    }
    data class ToolCallEnded(
        val seq: Long,
        val callId: String,
        val toolName: String,
        val outcome: ToolOutcome?,
        val durationMs: Long,
        val error: String? = null,
        val cancelled: Boolean = false,
    ) : AgentEvent {
        val stillWorking get() = outcome?.stillWorking ?: !cancelled
    }

    data class TaskStarted(val seq: Long, val callId: String, val task: ActiveBackgroundTask) : AgentEvent
    data class TaskCompleted(val task: BackgroundTaskRecord) : AgentEvent
    data class MessageArrived(val message: AgentMessage) : AgentEvent

    data class StepCompleted(
        val stepNumber: Int,
        val willContinue: Boolean,
        val discarded: Boolean = false,
    ) : AgentEvent

    data class CompactionStarted(
        val attempt: Int, val previous: Compaction?, val through: Long, val call: LlmCall,
    ) : AgentEvent
    data object CompactionCancelled : AgentEvent
    data class CompactionCompleted(val checkpoint: Compaction) : AgentEvent
    data class CompactionFailed(val error: String, val willRetry: Boolean) : AgentEvent
}
