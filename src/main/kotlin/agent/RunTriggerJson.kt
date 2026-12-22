package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.events.RuntimeEventArrived
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.agent.subagent.SubagentStarted
import ink.chyk.edelweiss.chat.ChatTrigger
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun RunTrigger.toTriggerJson() = buildJsonObject {
    put("seq", seq)
    when (val trigger = this@toTriggerJson) {
        is ChatTrigger.Message -> {
            put("kind", "message")
            put("isMentioned", trigger.isMentioned)
            put("isReplied", trigger.isReplied)
            put("isReplyToOther", trigger.isReplyToOther)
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
