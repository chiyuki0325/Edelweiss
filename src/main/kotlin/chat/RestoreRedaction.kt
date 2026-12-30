package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.chat.observation.ChatNode

/** 屏蔽名单可能在两次启动之间改变，恢复时也检查历史和引用预览。 */
internal fun BlockedUserPolicy.redact(chatId: String, node: ChatNode): ChatNode? = when (node) {
    is ChatNode.Message -> when {
        isBlocked(chatId, node.message.sender?.id) ->
            ChatNode.BlockedMessage(node.eventId, node.receivedAt, node.occurredAt, node.message.messageId, node.messageRowId)
        isBlocked(chatId, node.replyTarget?.sender?.id) -> node.copy(replyTarget = null)
        else -> node
    }
    is ChatNode.MessageEdited -> node.takeUnless { isBlocked(chatId, it.sender?.id) }
    is ChatNode.Reaction -> node.takeUnless { isBlocked(chatId, it.reaction.sender?.id) }
    is ChatNode.UserProfile -> node.takeUnless { isBlocked(chatId, it.user.id) }
    is ChatNode.UserUpdated -> node.takeUnless { isBlocked(chatId, it.currentUser.id) }
    is ChatNode.Service -> if (isBlocked(chatId, node.pinnedMessage?.sender?.id)) {
        node.copy(pinnedMessage = null)
    } else node
    else -> node
}
