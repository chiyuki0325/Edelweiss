package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.adapter.models.ChatEventPayload

internal fun ChatEventPayload.messageIdOrNull(): MessageId? = when (this) {
    is ChatEventPayload.Message -> messageId
    is ChatEventPayload.BlockedMessage -> messageId
    is ChatEventPayload.Edit -> messageId
    is ChatEventPayload.Reaction -> messageId
    is ChatEventPayload.Delete -> messageId
    is ChatEventPayload.Service -> null
}
