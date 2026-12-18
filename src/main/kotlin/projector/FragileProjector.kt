package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatServiceAction

/**
 * 开启投影时的投影器：一条消息只保留首次出现的节点，编辑和撤回更新原节点。
 *
 * 消息按 messageId 去重，重复到达的消息只合并自己发送相关的标志。
 * 回复和置顶引用的是事件发生当时看到的正文，之后目标消息被编辑或撤回时这些快照不变。
 * 这类投影会改写已经产出的旧节点，破坏模型缓存的稳定前缀，因此称为 Fragile。
 */
internal class FragileProjector(
    private val chatId: String,
    initialTitle: String? = null,
    initialUsers: Map<String, ContextUser> = emptyMap(),
) : Projector {
    private val nodes = mutableListOf<ContextNode>()
    private val users = initialUsers.toMutableMap()
    private var chatTitle: String? = initialTitle
    private val messagePositions = HashMap<String, Int>()

    @Synchronized
    override fun snapshot(): IntermediateContext = IntermediateContext(chatId, nodes.toList(), users.toMap(), chatTitle)

    @Synchronized
    override fun accept(event: ChatEvent, seq: Long): List<NodeWrite> {
        require(event.chatId == chatId) { "Event belongs to ${event.chatId}, expected $chatId" }
        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> addMessage(event, seq, payload)
            is ChatEventPayload.BlockedMessage -> {
                if (payload.messageId !in messagePositions) {
                    messagePositions[payload.messageId] = nodes.size
                    listOf(append(ContextNode.BlockedMessage(seq, event.receivedAt, event.occurredAt, payload.messageId)))
                } else emptyList()
            }
            is ChatEventPayload.Edit -> updateMessage(payload.messageId) { node ->
                node.copy(
                    message = node.message.copy(content = payload.content, attachments = payload.attachments),
                    editedAt = event.occurredAt,
                )
            }
            is ChatEventPayload.Delete -> updateMessage(payload.messageId) { node ->
                node.copy(deletedAt = node.deletedAt ?: event.occurredAt)
            }
            is ChatEventPayload.Reaction ->
                listOf(append(ContextNode.Reaction(seq, event.receivedAt, event.occurredAt, payload)))
            is ChatEventPayload.Service -> addService(event, seq, payload)
        }
    }

    private fun append(node: ContextNode): NodeWrite {
        val index = nodes.size
        nodes += node
        return NodeWrite(index, node)
    }

    private fun addMessage(event: ChatEvent, seq: Long, message: ChatEventPayload.Message): List<NodeWrite> {
        if (message.messageId in messagePositions) {
            return updateMessage(message.messageId) { node ->
                node.copy(message = node.message.copy(
                    isMyself = node.message.isMyself || message.isMyself,
                    isSelfSent = node.message.isSelfSent || message.isSelfSent,
                    isAssociatedChannelPost = node.message.isAssociatedChannelPost || message.isAssociatedChannelPost,
                ))
            }
        }

        val writes = ArrayList<NodeWrite>(2)
        message.sender?.let { sender ->
            val previous = users[sender.id]
            if (previous != null &&
                (previous.user.displayName != sender.displayName || previous.user.username != sender.username)
            ) {
                writes += append(ContextNode.UserRenamed(
                    seq, event.receivedAt, event.occurredAt, previous.user, sender, message.isMyself,
                ))
            }
            users[sender.id] = ContextUser(
                sender, previous?.firstSeenAt ?: event.receivedAt, event.receivedAt, (previous?.messageCount ?: 0) + 1,
            )
        }

        val replyTarget = message.replyToMessageId?.let(::messageSnapshot)
        messagePositions[message.messageId] = nodes.size
        writes += append(ContextNode.Message(seq, event.receivedAt, event.occurredAt, message, replyTarget))
        return writes
    }

    private fun addService(event: ChatEvent, seq: Long, service: ChatEventPayload.Service): List<NodeWrite> {
        val action = service.action
        val node = ContextNode.Service(
            seq,
            event.receivedAt,
            event.occurredAt,
            service,
            pinnedMessage = (action as? ChatServiceAction.MessagePinned)?.let { messageSnapshot(it.messageId) },
        )
        if (action is ChatServiceAction.ChatRenamed) chatTitle = action.newTitle
        return listOf(append(node))
    }

    private fun updateMessage(
        messageId: String,
        update: (ContextNode.Message) -> ContextNode.Message,
    ): List<NodeWrite> {
        val index = messagePositions[messageId] ?: return emptyList()
        val message = nodes[index] as? ContextNode.Message ?: return emptyList()
        val updated = update(message)
        nodes[index] = updated
        return listOf(NodeWrite(index, updated))
    }

    private fun messageSnapshot(messageId: String): MessageSnapshot? {
        val index = messagePositions[messageId] ?: return null
        val node = nodes[index] as? ContextNode.Message ?: return null
        return MessageSnapshot(node.message.sender, node.message.content)
    }
}
