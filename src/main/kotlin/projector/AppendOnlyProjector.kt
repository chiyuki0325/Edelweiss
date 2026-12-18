package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatServiceAction

/**
 * 关闭投影时（append only）模式的投影器。
 * 每个事件追加一个节点，编辑和撤回作为独立节点跟在原消息之后。
 * 已经产出的上下文节点不会再被改动，模型缓存的上下文前缀始终有效。
 *
 * render 层基于 nodes 和 chatTitle 渲染出最终扔给模型的上下文。
 * users 是用于计算 user renamed 的当前聊天用户列表快照，不被外部消费。
 * chatTitle 在 append only 模式下，只取第一次出现的值，后续的 chat title 更新不会被采纳，而是作为 Service 节点追加到 nodes 中。
 * compact 后，再更新 chatTitle。
 *
 * 相同 message ID 的两条消息事件（本地产生+聊天平台回传）在此模式下依然会被合并，
 * 它们一般出现在最底下，不会破坏稳定的前缀缓存
 */
internal class AppendOnlyProjector(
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
            is ChatEventPayload.Edit ->
                if (isBlockedMessage(payload.messageId)) emptyList()
                else listOf(append(ContextNode.MessageEdited(
                    seq, event.receivedAt, event.occurredAt,
                    payload.messageId, payload.content, payload.attachments, payload.sender,
                )))
            is ChatEventPayload.Delete ->
                if (isBlockedMessage(payload.messageId)) emptyList()
                else listOf(append(ContextNode.MessageDeleted(
                    seq, event.receivedAt, event.occurredAt, payload.messageId,
                )))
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

    private fun isBlockedMessage(messageId: String): Boolean =
        messagePositions[messageId]?.let { nodes[it] is ContextNode.BlockedMessage } == true

    private fun addMessage(event: ChatEvent, seq: Long, message: ChatEventPayload.Message): List<NodeWrite> {
        val existing = messagePositions[message.messageId]
        if (existing != null) {
            val node = nodes[existing] as? ContextNode.Message ?: return emptyList()
            val updated = node.copy(message = node.message.copy(
                isMyself = node.message.isMyself || message.isMyself,
                isSelfSent = node.message.isSelfSent || message.isSelfSent,
                isAssociatedChannelPost = node.message.isAssociatedChannelPost || message.isAssociatedChannelPost,
            ))
            nodes[existing] = updated
            return listOf(NodeWrite(existing, updated))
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
        val write = append(ContextNode.Service(
            seq,
            event.receivedAt,
            event.occurredAt,
            service,
            pinnedMessage = (action as? ChatServiceAction.MessagePinned)?.let { messageSnapshot(it.messageId) },
        ))
        // chatTitle 参与渲染，改它会让已缓存的前缀失效，所以只认第一次；后续改名已经作为 Service 节点追加在上面
        if (action is ChatServiceAction.ChatRenamed && chatTitle == null) chatTitle = action.newTitle
        return listOf(write)
    }

    private fun messageSnapshot(messageId: String): MessageSnapshot? {
        val index = messagePositions[messageId] ?: return null
        val message = nodes[index] as? ContextNode.Message ?: return null
        var content = message.message.content
        // 编辑在 append only 下是独立节点，快照要取事件到达前最后一次编辑的正文
        for (i in index + 1..nodes.lastIndex) {
            val node = nodes[i]
            if (node is ContextNode.MessageEdited && node.messageId == messageId) content = node.content
        }
        return MessageSnapshot(message.message.sender, content)
    }
}
