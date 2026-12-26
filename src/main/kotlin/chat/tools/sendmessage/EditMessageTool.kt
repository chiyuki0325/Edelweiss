package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageEditAdapter
import ink.chyk.edelweiss.adapter.ReactionAdapter
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.chat.ASSIGNED_WORK
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
private data class EditMessageArgs(
    @SerialName("message_id") val messageId: String,
    val text: String,
    @SerialName("still_working") val stillWorking: Boolean = false,
)

fun editMessageTool(
    agent: Agent,
    adapter: MessageEditAdapter,
    messageIds: MessageIdMapper,
    events: ChatEventRepository,
    hooks: List<SendMessageHook>,
): AgentTool = typedTool<EditMessageArgs>(
    name = "edit_message",
    description = "Replace the text or caption of a message you sent in this chat. Returns its ID and whether it was unchanged.",
    parameters = objectSchema {
        string("message_id", "ID of your original message.", required = true)
        string("text", "Complete replacement text or caption in Markdown.", required = true)
        boolean("still_working", "Continue working after this step. Defaults to false.")
    },
    lane = ToolExecutionLane.SERIAL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    validate = { args ->
        buildList {
            if (args.messageId.isBlank()) add("message_id must not be blank")
            if (args.text.isBlank()) add("text must not be blank")
        }
    },
) { args ->
    val id = messageIds.platformId(args.messageId, events)
        ?: return@typedTool ToolOutcome.error("Message ${args.messageId} is unavailable in this chat.")
    val context = SendMessageContext(
        text = args.text,
        replyToMessageId = null,
        hasAttachments = false,
        hasAssignedWork = agent.tempStates[ASSIGNED_WORK] == true,
        canReact = adapter is ReactionAdapter,
        states = agent.tempStates,
        editingMessageId = id,
    )
    for (hook in hooks) {
        val decision = hook.beforeSend(context)
        if (decision is SendMessageDecision.Reject) return@typedTool ToolOutcome.error(decision.message)
    }

    val result = try {
        adapter.editMessage(id, args.text)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        return@typedTool ToolOutcome.error("Failed to edit message ${args.messageId}: ${error.message ?: error.javaClass.simpleName}")
    }
    ToolOutcome.json(
        buildJsonObject {
            put("ok", true)
            put("message_id", args.messageId)
            put("unchanged", result.unchanged)
            result.editedAtMs?.let { put("edited_at", Instant.fromEpochMilliseconds(it).toString()) }
        },
        stillWorking = args.stillWorking,
    )
}
