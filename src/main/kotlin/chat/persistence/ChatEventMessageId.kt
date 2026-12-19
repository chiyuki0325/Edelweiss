package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.chat.model.ChatEventPayload

internal fun ChatEventPayload.messageIdOrNull(): String? = when (this) {
    is ChatEventPayload.Message -> messageId
    is ChatEventPayload.BlockedMessage -> messageId
    is ChatEventPayload.Edit -> messageId
    is ChatEventPayload.Reaction -> messageId
    is ChatEventPayload.Delete -> messageId
    is ChatEventPayload.Service -> null
}
