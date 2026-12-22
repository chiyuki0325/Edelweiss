package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentRequest
import ink.chyk.edelweiss.agent.BackgroundTaskCompleted
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.events.RuntimeEvent
import ink.chyk.edelweiss.agent.events.RuntimeEventArrived
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.agent.subagent.SubagentStarted
import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.chat.ChatAgentScheduler
import ink.chyk.edelweiss.chat.ChatTrigger
import ink.chyk.edelweiss.chat.timeline.ChatTimeline
import ink.chyk.edelweiss.media.VisionEntry
import kotlinx.serialization.json.*

internal val inspectorJson = Json { encodeDefaults = true }

internal inline fun <reified T> json(value: T): JsonElement = inspectorJson.encodeToJsonElement(value)

internal fun AgentRequest.toJson() = buildJsonObject {
    put("attempt", attempt)
    putJsonObject("structured") {
        put("seq", snapshot.seq)
        put("startedAt", snapshot.startedAt.toString())
        put("readUpToSeq", snapshot.readUpToSeq)
        put("estimatedTokens", snapshot.estimatedTokens)
        put("system", snapshot.system)
        put("leading", JsonArray(snapshot.leading.map { it.toJson() }))
        put("checkpoint", json(snapshot.checkpoint))
        put("entries", JsonArray(snapshot.entries.map { it.toJson() }))
        put("trailingPrompt", snapshot.trailingPrompt)
    }
    put("rendered", json(call))
}

private fun TimelineEntry.toJson() = buildJsonObject {
    put("seq", seq)
    fun entry(kind: String, data: JsonElement) {
        put("kind", kind)
        put("data", data)
    }
    when (val item = this@toJson) {
        is ChatTimeline.MetaEntry -> entry("meta", buildJsonObject {
            put("chatId", item.chatId)
            put("chatName", item.chatName)
        })
        is ChatTimeline.LeadingUserProfileEntry -> entry("profile", json(item.user))
        is ChatTimeline.Entry -> entry("chat", json(item.node))
        is AgentStep -> entry("step", json(item))
        is AgentMessage -> entry("mail", json(item))
        is BackgroundTaskRecord -> entry("task", json(item))
        is VisionEntry -> entry("vision", json(item.messages))
        is RuntimeEvent -> entry("runtime", buildJsonObject {
            put("id", item.id)
            put("type", item.type)
            put("at", item.at.toString())
            put("payload", when (val payload = item.payload) {
                is RuntimeEventPayload.TaskStillRunning -> json(payload)
                is RuntimeEventPayload.Raw -> JsonPrimitive(payload.body)
            })
        })
        else -> entry("other", JsonNull)
    }
}

internal fun ChatAgentScheduler.ChatSnapshot.toJson() = buildJsonObject {
    put("holds", json(scheduler.holds))
    put("runInFlight", scheduler.runInFlight)
    put("pending", JsonArray(scheduler.pending.map { it.toJson() }))
    put("active", JsonArray(scheduler.active.map { it.toJson() }))
    put("carriedOver", JsonArray(scheduler.carriedOver.map { it.toJson() }))
    put("debounceWaiting", debounceWaiting)
    put("debounceWindow", json(debounceWindow))
    put("runTriggers", JsonArray(runTriggers.map { it.toJson() }))
    put("batchDeadlineMs", batchDeadlineMs)
    put("pendingDebounceSeq", pendingDebounceSeq)
    put("interruptedAfterStep", interruptedAfterStep)
}

internal fun RunTrigger.toJson() = buildJsonObject {
    put("seq", seq)
    when (val trigger = this@toJson) {
        is ChatTrigger.Message -> {
            put("kind", "message")
            put("isMentioned", trigger.isMentioned)
            put("isReplied", trigger.isReplied)
            put("isAssociatedChannelPost", trigger.isAssociatedChannelPost)
        }
        is BackgroundTaskCompleted -> {
            put("kind", "taskCompleted")
            put("taskId", trigger.taskId)
        }
        is AgentMessageArrived -> {
            put("kind", "mail")
            put("messageId", trigger.messageId)
        }
        is RuntimeEventArrived -> {
            put("kind", "runtime")
            put("eventId", trigger.eventId)
            put("type", trigger.type)
        }
        is SubagentStarted -> {
            put("kind", "subagentStarted")
            put("childId", trigger.childId)
        }
        else -> put("kind", "other")
    }
}
