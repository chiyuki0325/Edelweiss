package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.projector.ContextNode

internal fun ContextNode.searchableText(): String? = when (this) {
    is ContextNode.Message -> if (deletedAt == null) message.content.plainText() else null
    is ContextNode.MessageEdited -> content.plainText()
    else -> null
}?.takeIf { it.isNotEmpty() }

internal val ContextNode.kind: String get() = when (this) {
    is ContextNode.Message -> "message"
    is ContextNode.MessageEdited -> "message_edited"
    is ContextNode.MessageDeleted -> "message_deleted"
    is ContextNode.BlockedMessage -> "blocked_message"
    is ContextNode.Reaction -> "reaction"
    is ContextNode.Service -> "service"
    is ContextNode.UserRenamed -> "user_renamed"
}

internal val ContextNode.relatedId: String? get() = when (this) {
    is ContextNode.Message -> message.messageId
    is ContextNode.MessageEdited -> messageId
    is ContextNode.MessageDeleted -> messageId
    is ContextNode.BlockedMessage -> messageId
    is ContextNode.Reaction -> reaction.messageId
    else -> null
}
