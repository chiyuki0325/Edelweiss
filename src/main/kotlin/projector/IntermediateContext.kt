package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

data class IntermediateContext(
    val chatId: String,
    val nodes: List<ContextNode> = emptyList(),
    val chatTitle: String? = null,
)

/** 回复和置顶引用当时看到的正文，不随目标的后续编辑或撤回变化。 */
@Serializable
data class MessageSnapshot(
    val sender: ChatUser?,
    val content: List<ChatContent>,
)

@Serializable
sealed interface ContextNode {
    val seq: Long
    val receivedAt: Instant
    val occurredAt: Instant

    @Serializable
    @SerialName("message")
    data class Message(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val message: ChatEventPayload.Message,
        val replyTarget: MessageSnapshot? = null,
        val deletedAt: Instant? = null,
    ) : ContextNode

    @Serializable
    @SerialName("message_edited")
    data class MessageEdited(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
        val content: List<ChatContent>,
        val attachments: List<ChatAttachment>,
        val sender: ChatUser?,
    ) : ContextNode

    @Serializable
    @SerialName("message_deleted")
    data class MessageDeleted(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ContextNode

    @Serializable
    @SerialName("blocked_message")
    data class BlockedMessage(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ContextNode

    @Serializable
    @SerialName("reaction")
    data class Reaction(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val reaction: ChatEventPayload.Reaction,
    ) : ContextNode

    @Serializable
    @SerialName("service")
    data class Service(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val service: ChatEventPayload.Service,
        val pinnedMessage: MessageSnapshot? = null,
    ) : ContextNode

    @Serializable
    @SerialName("user_renamed")
    data class UserRenamed(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val previousUser: ChatUser,
        val currentUser: ChatUser,
        val isMyself: Boolean,
    ) : ContextNode
}
