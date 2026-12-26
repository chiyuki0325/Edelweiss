package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.AttachmentSource
import ink.chyk.edelweiss.adapter.OutgoingAttachment
import ink.chyk.edelweiss.adapter.OutgoingMediaType
import ink.chyk.edelweiss.adapter.OutgoingMessage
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
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

const val SEND_MESSAGE_TOOL_NAME = "send_message"

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.chat.tools.sendmessage.SendMessageTool")

private val ATTACHMENT_TYPES = listOf("document", "photo", "video", "audio", "voice", "animation", "video_note")

@Serializable
private data class SendMessageAttachmentArg(
    val type: String,
    val path: String,
    @SerialName("file_name")
    val fileName: String? = null,
)

@Serializable
private data class SendMessageArgs(
    val text: String = "",
    @SerialName("reply_to")
    val replyTo: String? = null,
    @SerialName("still_working")
    val stillWorking: Boolean? = null,
    val attachments: List<SendMessageAttachmentArg> = emptyList(),
)

/**
 * 向当前聊天发送消息（支持回复与工作区媒体附件）。
 *
 * 发送前依次运行 [hooks]（如长度限制与防御性写作审查）；Markdown 解析、盘古化以及
 * 平台格式转换（Telegram HTML / OneBot 降级纯文本）统一交给对应平台的 `Adapter.sendMessage` 完成。
 */
fun sendMessageTool(
    agent: Agent,
    adapter: Adapter,
    workspaceRuntime: WorkspaceRuntime,
    messageIds: MessageIdMapper,
    events: ChatEventRepository,
    hooks: List<SendMessageHook> = emptyList(),
): AgentTool = typedTool<SendMessageArgs>(
    name = SEND_MESSAGE_TOOL_NAME,
    description = "Send a message in the current conversation, optionally with media attachments.",
    parameters = objectSchema {
        string(
            name = "text",
            description = "The message to send. When sending attachments, this becomes the caption.",
            required = true,
        )
        string(
            name = "reply_to",
            description = "A message id to reply to.",
        )
        boolean(
            name = "still_working",
            description =
                "Set to true if you need to continue running after this step's tool calls finish. " +
                    "Defaults to false.",
        )
        array(
            name = "attachments",
            description = "Media attachments to send from the workspace.",
        ) {
            objectItems {
                string(
                    name = "type",
                    description = "The type of media to send.",
                    enum = ATTACHMENT_TYPES,
                    required = true,
                )
                string(
                    name = "path",
                    description = "File path in the workspace.",
                    required = true,
                )
                string(
                    name = "file_name",
                    description = "Override filename (for document type only).",
                )
            }
        }
    },
    lane = ToolExecutionLane.SERIAL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    validate = { args ->
        buildList {
            if (args.text.isBlank() && args.attachments.isEmpty()) {
                add("text must not be blank when attachments is empty")
            }
            args.attachments.forEachIndexed { index, attachment ->
                if (parseMediaType(attachment.type) == null) {
                    add("attachments[$index].type must be one of ${ATTACHMENT_TYPES.joinToString(", ")}")
                }
                if (attachment.path.isBlank()) {
                    add("attachments[$index].path must not be blank")
                }
            }
        }
    },
) { args ->
    val replyTo = args.replyTo?.takeIf { it.isNotBlank() }?.let { id ->
        messageIds.platformId(id, events)
            ?: return@typedTool ToolOutcome.error("Message $id is unavailable in this chat.")
    }
    val hookContext = SendMessageContext(
        text = args.text,
        replyToMessageId = replyTo,
        hasAttachments = args.attachments.isNotEmpty(),
        hasAssignedWork = agent.tempStates[ASSIGNED_WORK] == true,
        canReact = adapter is ReactionAdapter,
        states = agent.tempStates,
    )

    for (hook in hooks) {
        when (val decision = hook.beforeSend(hookContext)) {
            SendMessageDecision.Allow -> Unit
            is SendMessageDecision.Reject -> return@typedTool ToolOutcome.text(
                text = decision.message,
                stillWorking = true,
                isError = true,
            )
        }
    }

    val outgoingAttachments = args.attachments.map { attachment ->
        OutgoingAttachment(
            type = requireNotNull(parseMediaType(attachment.type)),
            source = AttachmentSource { workspaceRuntime.openFile(attachment.path) },
            fileName = attachment.fileName?.takeIf { it.isNotBlank() },
        )
    }

    if (logger.isInfoEnabled) {
        val preview = if (args.text.length > 100) "${args.text.take(100)}..." else args.text
        logger.info(
            "send_message called: chatId={} replyTo={} attachments={} text={}",
            adapter.chatId,
            replyTo,
            outgoingAttachments.size,
            preview,
        )
    }

    val messageId = adapter.sendMessage(
        OutgoingMessage(
            text = args.text,
            replyToMessageId = replyTo,
            attachments = outgoingAttachments,
        ),
    )

    var ext: JsonObject? = null
    for (hook in hooks) {
        try {
            hook.afterSend(hookContext, messageId)?.let { fields ->
                ext = JsonObject(ext.orEmpty() + fields)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("SendMessageHook.afterSend failed: chatId={} messageId={}", adapter.chatId, messageId, error)
        }
    }

    ToolOutcome.json(
        element = buildJsonObject {
            put("ok", true)
            put("message_id", messageIds.modelVisibleId(messageId))
        },
        stillWorking = args.stillWorking ?: false,
        ext = ext,
    )
}

private fun parseMediaType(raw: String): OutgoingMediaType? = when (raw) {
    "photo" -> OutgoingMediaType.IMAGE
    "video" -> OutgoingMediaType.VIDEO
    "voice" -> OutgoingMediaType.VOICE
    "document" -> OutgoingMediaType.FILE
    "audio" -> OutgoingMediaType.AUDIO
    "animation" -> OutgoingMediaType.ANIMATION
    "video_note" -> OutgoingMediaType.VIDEO_NOTE
    else -> null
}
