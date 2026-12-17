package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * 单个聊天的会话上下文。启用投影时，消息节点留在首次出现的位置，编辑和撤回更新原节点。
 * 关闭投影时，编辑和撤回作为独立节点追加，保留已有的消息前缀。
 */
data class IntermediateContext(
    val chatId: String,
    val nodes: List<ContextNode> = emptyList(),
    val users: Map<String, ContextUser> = emptyMap(),
    val chatTitle: String? = null,
)

@Serializable
data class ContextUser(
    val user: ChatUser,
    val firstSeenAt: Instant,
    val lastSeenAt: Instant,
    val messageCount: Int,
)

/** 回复和置顶引用当时看到的正文，不随目标的后续编辑或撤回变化。 */
data class MessageSnapshot(
    val sender: ChatUser?,
    val content: List<ChatContent>,
)

sealed interface ContextNode {
    val seq: Long
    val receivedAt: Instant
    val occurredAt: Instant

    data class Message(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val message: ChatEventPayload.Message,
        val replyTarget: MessageSnapshot? = null,
        val editedAt: Instant? = null, // 只在投影模式下有值；append only 的编辑见 MessageEdited
        val deletedAt: Instant? = null, // 只在投影模式下有值；append only 的撤回见 MessageDeleted
    ) : ContextNode

    /**
     * 一次编辑事件，append only 模式下使用。
     *
     * 原消息节点保持不动，编辑后的正文作为独立节点追加在它后面。投影模式的编辑直接更新原 Message 节点，不产生这个节点。
     */
    data class MessageEdited(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
        val content: List<ChatContent>,
        val attachments: List<ChatAttachment>,
        val sender: ChatUser?,
    ) : ContextNode

    /**
     * 一次撤回事件，append only 模式下使用。
     *
     * 原消息节点保持不动，撤回作为独立节点追加在它后面。投影模式的撤回只给原 Message 节点记 deletedAt，不产生这个节点。
     */
    data class MessageDeleted(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ContextNode

    data class BlockedMessage(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ContextNode

    data class Reaction(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val reaction: ChatEventPayload.Reaction,
    ) : ContextNode

    data class Service(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val service: ChatEventPayload.Service,
        val pinnedMessage: MessageSnapshot? = null,
    ) : ContextNode

    data class UserRenamed(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val previousUser: ChatUser,
        val currentUser: ChatUser,
        val isMyself: Boolean,
    ) : ContextNode

    // todo: agent runtime 内部事件
}
