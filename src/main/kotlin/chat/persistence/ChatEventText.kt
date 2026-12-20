package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.chat.timeline.ChatNode

internal fun ChatNode.searchableText(): String? = when (this) {
    is ChatNode.Message -> if (deletedAt == null) message.content.plainText() else null
    is ChatNode.MessageEdited -> content.plainText()
    else -> null
}?.takeIf { it.isNotEmpty() }

internal val ChatNode.kind: String get() = when (this) {
    is ChatNode.Message -> "message"
    is ChatNode.MessageEdited -> "message_edited"
    is ChatNode.MessageDeleted -> "message_deleted"
    is ChatNode.BlockedMessage -> "blocked_message"
    is ChatNode.Reaction -> "reaction"
    is ChatNode.Service -> "service"
    is ChatNode.UserProfile -> "user_profile"
    is ChatNode.UserUpdated -> "user_updated"
}

internal val ChatNode.relatedId: String? get() = when (this) {
    is ChatNode.Message -> message.messageId
    is ChatNode.MessageEdited -> messageId
    is ChatNode.MessageDeleted -> messageId
    is ChatNode.BlockedMessage -> messageId
    is ChatNode.Reaction -> reaction.messageId
    else -> null
}
