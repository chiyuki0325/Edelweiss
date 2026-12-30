package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.observation.MessageSnapshot
import ink.chyk.edelweiss.database.tables.ChatMessagesTable as Messages
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

data class ArchivedChatEvent(
    val event: ChatEvent,
    val eventId: Long,
    val messageRowId: Long?,
    val targetRowId: Long?,
    val preview: MessageSnapshot?,
    val isNewMessage: Boolean,
)

internal data class IndexedMessage(val id: Long, val isNew: Boolean)

internal fun indexMessage(event: ChatEvent, eventId: Long): IndexedMessage? {
    val payload = event.payload
    if (payload is ChatEventPayload.Reaction || payload is ChatEventPayload.Service) return null
    val platformId = requireNotNull(payload.messageIdOrNull())
    val previous = Messages.selectAll().where {
        (Messages.chatId eq event.chatId) and (Messages.platformId eq platformId)
    }.singleOrNull()
    val message = payload as? ChatEventPayload.Message
    val original = message != null || payload is ChatEventPayload.BlockedMessage
    if (previous == null) {
        val id = Messages.insert {
            it[chatId] = event.chatId
            it[Messages.platformId] = platformId
            if (original) it[Messages.original] = eventId
            if (original || payload is ChatEventPayload.Edit) it[content] = eventId
            if (payload is ChatEventPayload.Delete) it[deleted] = eventId
            it[isMyself] = message?.isMyself == true
            it[isSelfSent] = message?.isSelfSent == true
            it[isAssociatedChannelPost] = message?.isAssociatedChannelPost == true
        }[Messages.id]
        return IndexedMessage(id, message != null)
    }

    val id = previous[Messages.id]
    Messages.update({ Messages.id eq id }) {
        if (original) {
            it[Messages.original] = previous[Messages.original] ?: eventId
            it[content] = previous[content] ?: eventId
            it[isMyself] = previous[isMyself] || message?.isMyself == true
            it[isSelfSent] = previous[isSelfSent] || message?.isSelfSent == true
            it[isAssociatedChannelPost] = previous[isAssociatedChannelPost] || message?.isAssociatedChannelPost == true
        }
        if (payload is ChatEventPayload.Edit) it[content] = eventId
        if (payload is ChatEventPayload.Delete) it[deleted] = previous[deleted] ?: eventId
    }
    return IndexedMessage(id, message != null && previous[Messages.original] == null)
}
