package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.parseArguments
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.llm.LlmEvent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val PREVIEW_LENGTH = 160

@Serializable
internal data class ActivityPreview(
    val kind: String,
    val text: String = "",
    val toolName: String? = null,
    val count: Int = 1,
)

internal class AgentActivity(val chatId: String? = null) {
    private val tools = linkedMapOf<Pair<Long, String>, ActivityPreview>()

    @Volatile
    var preview: ActivityPreview? = null
        private set

    @Synchronized
    fun update(event: AgentEvent): Boolean {
        val next = when (event) {
            is AgentEvent.RequestDelta -> when (val delta = event.delta) {
                is LlmEvent.ReasoningDelta -> append("reasoning", delta.text)
                is LlmEvent.TextDelta -> append("text", delta.text)
                is LlmEvent.ToolCallDelta -> {
                    val name = delta.name?.takeIf { it.isNotBlank() } ?: return false
                    ActivityPreview("preparing", toolName = name)
                }
                is LlmEvent.Completed -> return false
            }
            is AgentEvent.ToolCallStarted -> {
                val args = LlmJson.parseArguments(event.call.arguments) as? JsonObject
                val reason = listOf("reason", "intention", "original_motivation").firstNotNullOfOrNull { key ->
                    (args?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                }
                tools[event.seq to event.callId] = ActivityPreview(
                    "tool",
                    reason.orEmpty().take(PREVIEW_LENGTH).dropLastWhile { it.isHighSurrogate() },
                    event.toolName,
                )
                currentTool()
            }
            is AgentEvent.ToolCallEnded -> removeTool(event.seq, event.callId)
            is AgentEvent.TaskStarted -> removeTool(event.seq, event.callId)
            is AgentEvent.RequestStarted, is AgentEvent.RequestRetried, is AgentEvent.RequestFailed,
            is AgentEvent.StepCompleted, is AgentEvent.RunEnded -> {
                tools.clear()
                null
            }
            else -> return false
        }
        if (preview == next) return false
        preview = next
        return true
    }

    private fun append(kind: String, delta: String): ActivityPreview {
        val previous = preview?.takeIf { it.kind == kind }?.text.orEmpty()
        val text = (previous + delta.takeLast(PREVIEW_LENGTH)).takeLast(PREVIEW_LENGTH).dropWhile { it.isLowSurrogate() }
        return ActivityPreview(kind, text)
    }

    private fun currentTool() = tools.values.last().copy(count = tools.size)

    private fun removeTool(seq: Long, callId: String): ActivityPreview? {
        if (tools.remove(seq to callId) == null) return preview
        return if (tools.isEmpty()) null else currentTool()
    }
}
