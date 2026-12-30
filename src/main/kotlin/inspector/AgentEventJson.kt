package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.timeline.stepContent
import kotlinx.serialization.json.*

internal fun AgentEvent.toJson(detailed: Boolean) = buildJsonObject {
    fun request(type: String, seq: Long, attempt: Int) {
        put("type", type)
        put("seq", seq)
        put("attempt", attempt)
    }

    when (val event = this@toJson) {
        is AgentEvent.RunStarted -> {
            put("type", "runStarted")
            put("reasons", JsonArray(event.reasons.map { it.toTriggerJson() }))
        }
        is AgentEvent.RunEnded -> {
            put("type", "runEnded")
            put("reason", event.reason.name)
            put("handledUpToSeq", event.handledUpToSeq)
            if (detailed) put("error", event.error)
        }
        is AgentEvent.RequestStarted -> {
            request("requestStarted", event.request.snapshot.seq, event.request.attempt)
            put("model", event.model)
            if (detailed) put("request", event.request.toJson())
        }
        is AgentEvent.RequestDelta -> {
            request("requestDelta", event.seq, event.attempt)
            if (detailed) put("delta", json(event.delta))
        }
        is AgentEvent.RequestCompleted -> {
            request("requestCompleted", event.seq, event.attempt)
            put("durationMs", event.durationMs)
            put("usage", json(event.result.usage))
            put("finishReason", event.result.finishReason)
            if (detailed) {
                put("content", json(event.result.stepContent()))
                put("cacheUsage", json(event.cacheUsage))
            }
        }
        is AgentEvent.RequestFailed -> {
            request("requestFailed", event.seq, event.attempt)
            put("durationMs", event.durationMs)
            put("cancelled", event.cancelled)
            if (detailed) put("error", event.error)
        }
        is AgentEvent.RequestRetried -> {
            request("requestRetried", event.seq, event.attempt)
            put("aborted", event.aborted)
        }
        is AgentEvent.ToolCallStarted -> {
            put("type", "toolCallStarted")
            put("seq", event.seq)
            put("callId", event.callId)
            put("toolName", event.toolName)
            if (detailed) put("arguments", event.call.arguments)
        }
        is AgentEvent.ToolCallEnded -> {
            put("type", "toolCallEnded")
            put("seq", event.seq)
            put("callId", event.callId)
            put("toolName", event.toolName)
            put("durationMs", event.durationMs)
            put("stillWorking", event.stillWorking)
            put("isError", event.error != null || event.outcome?.isError == true)
            put("cancelled", event.cancelled)
            if (detailed) {
                put("content", json(event.outcome?.content))
                put("error", event.error)
            }
        }
        is AgentEvent.TaskStarted -> {
            put("type", "taskStarted")
            put("seq", event.seq)
            put("taskId", event.task.id)
            put("callId", event.callId)
            put("toolName", event.task.toolName)
            if (detailed) put("task", json(event.task))
        }
        is AgentEvent.TaskCompleted -> {
            put("type", "taskCompleted")
            put("taskId", event.task.id)
            put("status", event.task.status.name)
            if (detailed) put("task", json(event.task))
        }
        is AgentEvent.MessageArrived -> {
            put("type", "messageArrived")
            put("seq", event.message.seq)
            if (detailed) put("message", json(event.message))
        }
        is AgentEvent.StepCompleted -> {
            put("type", "stepCompleted")
            put("seq", event.step.seq)
            put("stepNumber", event.stepNumber)
            put("readUpToSeq", event.readUpToSeq)
            put("willContinue", event.willContinue)
            if (detailed) put("step", json(event.step))
        }
        is AgentEvent.CompactionStarted -> {
            put("type", "compactionStarted")
            put("attempt", event.attempt)
            put("cutoffSeq", event.cutoffSeq)
            if (detailed) {
                put("previous", json(event.previous))
                put("call", json(event.call))
            }
        }
        AgentEvent.CompactionCancelled -> put("type", "compactionCancelled")
        is AgentEvent.CompactionCompleted -> {
            put("type", "compactionCompleted")
            put("cutoffSeq", event.checkpoint.cutoffSeq)
            if (detailed) put("checkpoint", json(event.checkpoint))
        }
        is AgentEvent.CompactionFailed -> {
            put("type", "compactionFailed")
            put("willRetry", event.willRetry)
            if (detailed) put("error", event.error)
        }
    }
}
