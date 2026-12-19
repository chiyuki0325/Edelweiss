package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction

class ChatProjector(private val nextSeq: () -> Long) {
    fun project(event: ChatEvent, timeline: ChatTimeline, readUpToSeq: Long): ChatMutation {
        require(event.chatId == timeline.chatId)
        val at = event.receivedAt
        val time = event.occurredAt
        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> message(event, timeline, payload)
            is ChatEventPayload.BlockedMessage ->
                if (timeline.original(payload.messageId) != null) ChatMutation()
                else ChatMutation(listOf(ChatNode.BlockedMessage(nextSeq(), at, time, payload.messageId)))
            is ChatEventPayload.Edit -> change(timeline, payload.messageId, readUpToSeq,
                replace = { node ->
                    node.copy(message = node.message.copy(content = payload.content, attachments = payload.attachments))
                },
                append = {
                    ChatNode.MessageEdited(nextSeq(), at, time, payload.messageId,
                        payload.content, payload.attachments, payload.sender)
                },
            )
            is ChatEventPayload.Delete -> change(timeline, payload.messageId, readUpToSeq,
                replace = { it.copy(deletedAt = it.deletedAt ?: time) },
                append = { ChatNode.MessageDeleted(nextSeq(), at, time, payload.messageId) },
            )
            is ChatEventPayload.Reaction -> ChatMutation(listOf(ChatNode.Reaction(nextSeq(), at, time, payload)))
            is ChatEventPayload.Service -> {
                val action = payload.action
                val pinned = (action as? ChatServiceAction.MessagePinned)?.let { timeline.currentMessage(it.messageId) }
                ChatMutation(
                    appended = listOf(ChatNode.Service(nextSeq(), at, time, payload, pinned)),
                    title = (action as? ChatServiceAction.ChatRenamed)?.newTitle,
                )
            }
        }
    }

    private fun change(
        timeline: ChatTimeline,
        id: String,
        readUpToSeq: Long,
        replace: (ChatNode.Message) -> ChatNode.Message,
        append: () -> ChatNode,
    ): ChatMutation {
        val original = timeline.original(id)
        if (original is ChatNode.BlockedMessage) return ChatMutation()
        if (original is ChatNode.Message && original.seq > readUpToSeq) {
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
            if (original !is ChatNode.Message) return ChatMutation()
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

        val nodes = ArrayList<ChatNode>(2)
        val sender = message.sender
        val previous = sender?.let { timeline.user(it.id) }
        if (sender != null && previous != null &&
            (previous.displayName != sender.displayName || previous.username != sender.username)
        ) {
            nodes += ChatNode.UserRenamed(nextSeq(), event.receivedAt, event.occurredAt,
                previous, sender, message.isMyself)
        }
        nodes += ChatNode.Message(nextSeq(), event.receivedAt, event.occurredAt, message,
            message.replyToMessageId?.let(timeline::currentMessage))
        return ChatMutation(nodes, user = sender?.takeIf { it != previous })
    }
}
