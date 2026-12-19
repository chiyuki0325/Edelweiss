package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatServiceAction
import ink.chyk.edelweiss.adapter.models.ChatUser

/** 同一次投影的落库和内存更新共用这一份变更。 */
data class ChatMutation(
    val appended: List<ContextNode> = emptyList(),
    val replaced: List<ContextNode> = emptyList(),
    val removed: List<Long> = emptyList(),
    val user: ChatUser? = null,
    val title: String? = null,
)

class Projector(private val nextSeq: () -> Long) {
    fun project(event: ChatEvent, timeline: ChatTimeline, readUpToSeq: Long): ChatMutation {
        require(event.chatId == timeline.chatId)
        val at = event.receivedAt
        val time = event.occurredAt
        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> message(event, timeline, payload)
            is ChatEventPayload.BlockedMessage ->
                if (timeline.original(payload.messageId) != null) ChatMutation()
                else ChatMutation(listOf(ContextNode.BlockedMessage(nextSeq(), at, time, payload.messageId)))
            is ChatEventPayload.Edit -> change(timeline, payload.messageId, readUpToSeq,
                replace = { node ->
                    node.copy(message = node.message.copy(content = payload.content, attachments = payload.attachments))
                },
                append = {
                    ContextNode.MessageEdited(nextSeq(), at, time, payload.messageId,
                        payload.content, payload.attachments, payload.sender)
                },
            )
            is ChatEventPayload.Delete -> change(timeline, payload.messageId, readUpToSeq,
                replace = { it.copy(deletedAt = it.deletedAt ?: time) },
                append = { ContextNode.MessageDeleted(nextSeq(), at, time, payload.messageId) },
            )
            is ChatEventPayload.Reaction -> ChatMutation(listOf(ContextNode.Reaction(nextSeq(), at, time, payload)))
            is ChatEventPayload.Service -> {
                val action = payload.action
                val pinned = (action as? ChatServiceAction.MessagePinned)?.let { timeline.preview(it.messageId) }
                ChatMutation(
                    appended = listOf(ContextNode.Service(nextSeq(), at, time, payload, pinned)),
                    title = (action as? ChatServiceAction.ChatRenamed)?.newTitle,
                )
            }
        }
    }

    private fun change(
        timeline: ChatTimeline,
        id: String,
        readUpToSeq: Long,
        replace: (ContextNode.Message) -> ContextNode.Message,
        append: () -> ContextNode,
    ): ChatMutation {
        val original = timeline.original(id)
        if (original is ContextNode.BlockedMessage) return ChatMutation()
        if (original is ContextNode.Message && original.seq > readUpToSeq) {
            return ChatMutation(replaced = listOf(replace(original)))
        }
        // 原消息已读、已压缩和从未收到过时，都只合并未读变更。
        val previous = timeline.latestChange(id)?.seq?.takeIf { it > readUpToSeq }
        return ChatMutation(appended = listOf(append()), removed = listOfNotNull(previous))
    }

    private fun message(
        event: ChatEvent,
        timeline: ChatTimeline,
        message: ChatEventPayload.Message,
    ): ChatMutation {
        val original = timeline.original(message.messageId)
        if (original != null) {
            if (original !is ContextNode.Message) return ChatMutation()
            // 双适配器可能迟到补全回声标志。即使已经读过，也只合并这些标志。
            val old = original.message
            val merged = old.copy(
                isMyself = old.isMyself || message.isMyself,
                isSelfSent = old.isSelfSent || message.isSelfSent,
                isAssociatedChannelPost = old.isAssociatedChannelPost || message.isAssociatedChannelPost,
            )
            return if (old == merged) ChatMutation()
            else ChatMutation(replaced = listOf(original.copy(message = merged)))
        }

        val nodes = ArrayList<ContextNode>(2)
        val sender = message.sender
        val previous = sender?.let { timeline.user(it.id) }
        if (sender != null && previous != null &&
            (previous.displayName != sender.displayName || previous.username != sender.username)
        ) {
            nodes += ContextNode.UserRenamed(nextSeq(), event.receivedAt, event.occurredAt,
                previous, sender, message.isMyself)
        }
        nodes += ContextNode.Message(nextSeq(), event.receivedAt, event.occurredAt, message,
            message.replyToMessageId?.let(timeline::preview))
        return ChatMutation(nodes, user = sender?.takeIf { it != previous })
    }
}
