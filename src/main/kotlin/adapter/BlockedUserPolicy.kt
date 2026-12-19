package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.adapter.models.ChatEventPayload

/**
 * 按 chat 配置的屏蔽用户名单。
 *
 * 被屏蔽发送者的普通消息脱敏成 [ChatEventPayload.BlockedMessage]，编辑和反应直接丢弃；
 * 其余事件原样通过。
 */
class BlockedUserPolicy(blockedUserIdsByChat: Map<String, Collection<String>>) {
    private val blockedUserIdsByChat: Map<String, Set<String>> =
        blockedUserIdsByChat.mapValues { (_, userIds) -> userIds.toSet() }

    fun isBlocked(chatId: String, userId: String?): Boolean =
        userId != null && userId in blockedUserIdsByChat[chatId].orEmpty()

    /** 返回 null 表示这条事件应丢弃。 */
    fun redact(event: ChatEvent): ChatEvent? = when (val payload = event.payload) {
        is ChatEventPayload.Message ->
            if (isBlocked(event.chatId, payload.sender?.id)) {
                event.copy(payload = ChatEventPayload.BlockedMessage(payload.messageId))
            } else {
                event
            }

        is ChatEventPayload.Edit ->
            if (isBlocked(event.chatId, payload.sender?.id)) null else event

        is ChatEventPayload.Reaction ->
            if (isBlocked(event.chatId, payload.sender?.id)) null else event

        else -> event
    }

    /** 屏蔽名单可能在两次启动之间改变，恢复时也检查历史和引用预览。 */
    fun redact(chatId: String, node: ContextNode): ContextNode? = when (node) {
        is ContextNode.Message -> when {
            isBlocked(chatId, node.message.sender?.id) ->
                ContextNode.BlockedMessage(node.seq, node.receivedAt, node.occurredAt, node.message.messageId)
            isBlocked(chatId, node.replyTarget?.sender?.id) -> node.copy(replyTarget = null)
            else -> node
        }
        is ContextNode.MessageEdited -> node.takeUnless { isBlocked(chatId, it.sender?.id) }
        is ContextNode.Reaction -> node.takeUnless { isBlocked(chatId, it.reaction.sender?.id) }
        is ContextNode.UserRenamed -> node.takeUnless { isBlocked(chatId, it.currentUser.id) }
        is ContextNode.Service -> if (isBlocked(chatId, node.pinnedMessage?.sender?.id)) {
            node.copy(pinnedMessage = null)
        } else node
        else -> node
    }
}
