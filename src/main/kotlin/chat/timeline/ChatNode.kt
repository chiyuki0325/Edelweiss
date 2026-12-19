package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 回复和置顶引用当时看到的正文，不随目标的后续编辑或撤回变化。 */
@Serializable
data class MessageSnapshot(
    val sender: ChatUser?,
    val content: List<ChatContent>,
)

@Serializable
sealed interface ChatNode {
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
    ) : ChatNode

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
    ) : ChatNode

    @Serializable
    @SerialName("message_deleted")
    data class MessageDeleted(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ChatNode

    @Serializable
    @SerialName("blocked_message")
    data class BlockedMessage(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
    ) : ChatNode

    @Serializable
    @SerialName("reaction")
    data class Reaction(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val reaction: ChatEventPayload.Reaction,
    ) : ChatNode

    @Serializable
    @SerialName("service")
    data class Service(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val service: ChatEventPayload.Service,
        val pinnedMessage: MessageSnapshot? = null,
    ) : ChatNode

    @Serializable
    @SerialName("user_renamed")
    data class UserRenamed(
        override val seq: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val previousUser: ChatUser,
        val currentUser: ChatUser,
        val isMyself: Boolean,
    ) : ChatNode
}
