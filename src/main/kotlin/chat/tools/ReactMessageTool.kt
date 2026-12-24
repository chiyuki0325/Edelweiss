package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.adapter.ReactionAdapter
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

const val REACT_MESSAGE_TOOL_NAME = "react_message"

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.chat.tools.ReactMessageTool")

@Serializable
private data class ReactMessageArgs(
    @SerialName("message_id")
    val messageId: String,
    val emoji: String,
)

/**
 * 给当前聊天中的一条消息添加轻量 emoji reaction。
 *
 * 可用 emoji 由平台在每次调用时查询，本地只额外排除配置里的 [disabledReactions]。
 * 提示词和 schema 不列可用列表，模型只能通过失败结果得知当前 chat 接受哪些 emoji。
 */
fun reactMessageTool(
    adapter: ReactionAdapter,
    disabledReactions: List<String>,
    messageIds: MessageIdMapper,
    events: ChatEventRepository,
): AgentTool = typedTool<ReactMessageArgs>(
    name = REACT_MESSAGE_TOOL_NAME,
    description =
        "Add a lightweight emoji reaction to a message in the current chat. " +
            "Use this as a low-disturbance alternative to send_message when a small acknowledgement, " +
            "agreement, thanks, or amusement is enough.",
    parameters = objectSchema {
        string(
            name = "message_id",
            description = "A message id from the chat context to react to.",
            required = true,
        )
        string(
            name = "emoji",
            description = "The reaction emoji to add.",
            required = true,
        )
    },
    lane = ToolExecutionLane.SERIAL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    validate = { args ->
        buildList {
            if (args.messageId.isBlank()) add("message_id must not be blank")
            if (args.emoji.isBlank()) add("emoji must not be blank")
        }
    },
) { args ->
    val messageId = messageIds.platformId(args.messageId, events)
        ?: return@typedTool ToolOutcome.error("Message ${args.messageId} is unavailable in this chat.")
    // 查询失败时不阻断发送，交给平台校验；查询成功时先本地过滤，避免把注定失败的调用发出去。
    val available = try {
        adapter.availableReactionEmojis()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn(
            "Failed to query available reactions: chatId={} messageId={}",
            adapter.chatId,
            args.messageId,
            error,
        )
        null
    }
    val emoji = adapter.normalizeReactionEmoji(args.emoji)
    val disabled = disabledReactions.map(adapter::normalizeReactionEmoji)
    val allowed = available?.filterNot { it in disabled }

    if (allowed != null && emoji !in allowed) {
        return@typedTool ToolOutcome.error(reactionNotAllowedMessage(args.emoji, allowed))
    }

    try {
        adapter.sendReaction(messageId, emoji)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn(
            "react_message failed: chatId={} messageId={} emoji={}",
            adapter.chatId,
            args.messageId,
            emoji,
            error,
        )
        val allowedHint = allowed
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(separator = " ", prefix = " Allowed reaction emoji: ", postfix = ".")
            .orEmpty()
        return@typedTool ToolOutcome.error(
            "Failed to add reaction: ${error.message ?: error.javaClass.simpleName}.$allowedHint",
        )
    }

    logger.info(
        "react_message called: chatId={} messageId={} emoji={}",
        adapter.chatId,
        args.messageId,
        emoji,
    )
    ToolOutcome.json(
        element = buildJsonObject {
            put("ok", true)
            put("message_id", args.messageId)
            put("emoji", emoji)
        },
        stillWorking = false,
    )
}

private fun reactionNotAllowedMessage(emoji: String, allowed: List<String>): String =
    if (allowed.isEmpty()) {
        "No reaction emoji is allowed in this chat; \"$emoji\" cannot be used."
    } else {
        "Reaction emoji \"$emoji\" is not allowed in this chat. " +
            "Allowed reaction emoji: ${allowed.joinToString(" ")}"
    }
