package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.persistence.ArchivedChatEvent

class ChatProjector(private val nextSeq: () -> Long) {
    fun project(archive: ArchivedChatEvent, timeline: ChatTimeline, readUpToSeq: Long): ChatMutation =
        project(archive.event, timeline, readUpToSeq, archive)

    fun project(
        event: ChatEvent, timeline: ChatTimeline, readUpToSeq: Long,
        archive: ArchivedChatEvent? = null,
    ): ChatMutation {
        require(event.chatId == timeline.chatId)
        val at = event.receivedAt
        val time = event.occurredAt
        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> message(event, timeline, payload, archive)
            is ChatEventPayload.BlockedMessage ->
                if (timeline.original(payload.messageId) != null) ChatMutation()
                else ChatMutation(listOf(ChatNode.BlockedMessage(nextSeq(), at, time, payload.messageId, archive?.messageRowId)))
            is ChatEventPayload.Edit -> edit(event, timeline, payload, readUpToSeq, archive)
            is ChatEventPayload.Delete -> change(timeline, payload.messageId, readUpToSeq,
                replace = { it.copy(deletedAt = it.deletedAt ?: time) },
                append = { ChatNode.MessageDeleted(nextSeq(), at, time, payload.messageId, archive?.messageRowId) },
            )
            is ChatEventPayload.Reaction -> ChatMutation(listOf(ChatNode.Reaction(nextSeq(), at, time, payload, archive?.targetRowId)))
            is ChatEventPayload.Service -> {
                val action = payload.action
                val pinned = if (archive != null) archive.preview else {
                    (action as? ChatServiceAction.MessagePinned)?.let { timeline.currentMessage(it.messageId) }
                }
                ChatMutation(
                    appended = listOf(ChatNode.Service(nextSeq(), at, time, payload, pinned, archive?.targetRowId)),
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

    private fun edit(
        event: ChatEvent,
        timeline: ChatTimeline,
        payload: ChatEventPayload.Edit,
        readUpToSeq: Long,
        archive: ArchivedChatEvent?,
    ): ChatMutation {
        val original = timeline.original(payload.messageId)
        if (original is ChatNode.BlockedMessage) return ChatMutation()
        val isSelfSent = (original as? ChatNode.Message)?.message?.isSelfSent == true
        val isMyself = (original as? ChatNode.Message)?.message?.isMyself == true
        val (profileNode, updatedUser) = projectSender(
            event, timeline, payload.sender,
            isMyself = isMyself,
            isSelfSent = isSelfSent,
        )
        val change = change(timeline, payload.messageId, readUpToSeq,
            replace = { node ->
                node.copy(
                    message = node.message.copy(content = payload.content, attachments = payload.attachments),
                    contentEventId = archive?.eventId,
                )
            },
            append = {
                ChatNode.MessageEdited(nextSeq(), event.receivedAt, event.occurredAt, payload.messageId,
                    payload.content, payload.attachments, payload.sender, archive?.eventId, archive?.messageRowId)
            },
        )
        return change.copy(
            appended = listOfNotNull(profileNode) + change.appended,
            user = updatedUser,
        )
    }

    private fun message(
        event: ChatEvent,
        timeline: ChatTimeline,
        message: ChatEventPayload.Message,
        archive: ArchivedChatEvent?,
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

        val (profileNode, updatedUser) = projectSender(
            event, timeline, message.sender,
            isMyself = message.isMyself,
            isSelfSent = message.isSelfSent,
        )
        val nodes = buildList(2) {
            profileNode?.let(::add)
            add(
                ChatNode.Message(
                    nextSeq(), event.receivedAt, event.occurredAt, message,
                    if (archive != null) archive.preview else message.replyToMessageId?.let(timeline::currentMessage),
                    messageRowId = archive?.messageRowId, contentEventId = archive?.eventId,
                    targetRowId = archive?.targetRowId,
                ),
            )
        }
        return ChatMutation(nodes, user = updatedUser)
    }

    private fun projectSender(
        event: ChatEvent,
        timeline: ChatTimeline,
        sender: ChatUser?,
        isMyself: Boolean,
        isSelfSent: Boolean,
    ): Pair<ChatNode?, ChatUser?> {
        val previous = sender?.let { timeline.user(it.id) }
        val profileNode = if (sender != null && !isSelfSent) {
            when {
                !timeline.isUserAnnounced(sender.id) -> ChatNode.UserProfile(
                    nextSeq(), event.receivedAt, event.occurredAt,
                    sender, isMyself,
                )
                previous != null && previous.profileFields() != sender.profileFields() -> ChatNode.UserUpdated(
                    nextSeq(), event.receivedAt, event.occurredAt,
                    previous, sender, isMyself,
                )
                else -> null
            }
        } else null
        val updatedUser = sender?.takeIf { !isSelfSent && it != previous }
        return profileNode to updatedUser
    }
}
