package ink.chyk.edelweiss.chat.observation

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser

internal data class ChatRecord(val id: Long, val event: ChatEvent)

internal data class ChatProjection(val nodes: List<ChatNode>, val seenUsers: Map<String, ChatUser>)

/** 输入按归档顺序排列。游标及以前的记录仅用于还原本批涉及的原消息和引用。 */
internal fun projectChat(
    records: List<ChatRecord>,
    cursor: Long,
    seenUsers: Map<String, ChatUser>,
    messageIds: Map<String, Long>,
    blocked: BlockedUserPolicy,
): ChatProjection {
    val messages = mutableMapOf<String, ChatNode.Message>()
    val hidden = mutableSetOf<String>()
    val changes = mutableMapOf<String, Long>()
    val visible = linkedMapOf<Long, ChatNode>()

    fun preview(id: String): MessageSnapshot? {
        val node = messages[id] ?: return null
        if (node.deletedAt != null) return null
        return MessageSnapshot(node.message.sender, node.message.content)
    }

    fun change(id: String, node: ChatNode) {
        changes.put(id, node.eventId)?.let(visible::remove)
        visible[node.eventId] = node
    }

    for ((id, event) in records) {
        val payload = blocked.redact(event)?.payload ?: continue
        val at = event.receivedAt
        val time = event.occurredAt
        when (payload) {
            is ChatEventPayload.Message -> {
                val key = payload.messageId
                if (key in hidden) continue
                val old = messages[key]
                val node = if (old == null) {
                    val target = payload.replyToMessageId
                    ChatNode.Message(id, at, time, payload, target?.let(::preview),
                        messageRowId = messageIds[key], contentEventId = id, targetRowId = messageIds[target])
                } else {
                    val first = old.message
                    old.copy(message = first.copy(
                        isMyself = first.isMyself || payload.isMyself,
                        isSelfSent = first.isSelfSent || payload.isSelfSent,
                        isAssociatedChannelPost = first.isAssociatedChannelPost || payload.isAssociatedChannelPost,
                    ))
                }
                messages[key] = node
                if (node.eventId > cursor) visible[node.eventId] = node
            }
            is ChatEventPayload.BlockedMessage -> {
                val key = payload.messageId
                if (key !in messages && hidden.add(key) && id > cursor) {
                    visible[id] = ChatNode.BlockedMessage(id, at, time, key, messageIds[key])
                }
            }
            is ChatEventPayload.Edit -> {
                val key = payload.messageId
                if (key in hidden) continue
                val old = messages[key]
                if (old != null) {
                    if (old.deletedAt != null) continue
                    val edited = old.copy(
                        message = old.message.copy(content = payload.content, attachments = payload.attachments),
                        contentEventId = id,
                    )
                    messages[key] = edited
                    if (old.eventId > cursor) {
                        visible[old.eventId] = edited
                        continue
                    }
                }
                if (id > cursor) change(key, ChatNode.MessageEdited(
                    id, at, time, key, payload.content, payload.attachments, payload.sender, id, messageIds[key],
                ))
            }
            is ChatEventPayload.Delete -> {
                val key = payload.messageId
                if (key in hidden) continue
                val old = messages[key]
                if (old != null) {
                    if (old.deletedAt != null) continue
                    val deleted = old.copy(deletedAt = time)
                    messages[key] = deleted
                    if (old.eventId > cursor) {
                        visible[old.eventId] = deleted
                        continue
                    }
                }
                if (id > cursor) change(key, ChatNode.MessageDeleted(id, at, time, key, messageIds[key]))
            }
            is ChatEventPayload.Reaction -> if (id > cursor) {
                visible[id] = ChatNode.Reaction(id, at, time, payload, messageIds[payload.messageId])
            }
            is ChatEventPayload.Service -> if (id > cursor) {
                val target = (payload.action as? ChatServiceAction.MessagePinned)?.messageId
                visible[id] = ChatNode.Service(id, at, time, payload, target?.let(::preview), messageIds[target])
            }
        }
    }

    return introduceSpeakers(visible.values, seenUsers)
}

private fun introduceSpeakers(
    visible: Collection<ChatNode>,
    seenUsers: Map<String, ChatUser>,
): ChatProjection {
    val seen = seenUsers.toMutableMap()
    val nodes = buildList {
        for (node in visible) {
            if (node is ChatNode.Message && node.message.isSelfSent) continue
            val sender = when (node) {
                is ChatNode.Message -> node.message.sender.takeIf { node.deletedAt == null }
                is ChatNode.MessageEdited -> node.sender
                else -> null
            }
            if (sender != null) {
                val previous = seen.put(sender.id, sender)
                if (previous == null) {
                    add(ChatNode.UserProfile(node.eventId, node.receivedAt, node.occurredAt, sender))
                } else if (previous.profileFields() != sender.profileFields()) {
                    add(ChatNode.UserUpdated(node.eventId, node.receivedAt, node.occurredAt, previous, sender))
                }
            }
            add(node)
        }
    }
    return ChatProjection(nodes, seen)
}
