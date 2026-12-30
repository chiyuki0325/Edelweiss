package ink.chyk.edelweiss.chat.observation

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
    val eventId: Long
    val receivedAt: Instant
    val occurredAt: Instant
    val targetRowId: Long? get() = null

    @Serializable
    @SerialName("message")
    data class Message(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val message: ChatEventPayload.Message,
        val replyTarget: MessageSnapshot? = null,
        val deletedAt: Instant? = null,
        val messageRowId: Long? = null,
        val contentEventId: Long? = null,
        override val targetRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("message_edited")
    data class MessageEdited(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
        val content: List<ChatContent>,
        val attachments: List<ChatAttachment?>,
        val sender: ChatUser?,
        val contentEventId: Long? = null,
        override val targetRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("message_deleted")
    data class MessageDeleted(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
        override val targetRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("blocked_message")
    data class BlockedMessage(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val messageId: String,
        val messageRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("reaction")
    data class Reaction(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val reaction: ChatEventPayload.Reaction,
        override val targetRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("service")
    data class Service(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val service: ChatEventPayload.Service,
        val pinnedMessage: MessageSnapshot? = null,
        override val targetRowId: Long? = null,
    ) : ChatNode

    @Serializable
    @SerialName("user_profile")
    data class UserProfile(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val user: ChatUser,
        val isMyself: Boolean = false,
    ) : ChatNode

    @Serializable
    @SerialName("user_updated")
    data class UserUpdated(
        override val eventId: Long,
        override val receivedAt: Instant,
        override val occurredAt: Instant,
        val previousUser: ChatUser,
        val currentUser: ChatUser,
        val isMyself: Boolean = false,
    ) : ChatNode
}

/** 参与 `<user-profile>` 渲染与 `<user-updated>` 变更判定的规范化字段视图。 */
internal data class UserProfileFields(
    val name: String,
    val username: String?,
    val tag: String?,
    val role: String?,
) {
    fun attributes(): List<Pair<String, String?>> = listOf(
        "name" to name,
        "username" to username,
        "tag" to tag,
        "role" to role,
    )
}

internal fun ChatUser.profileFields(name: String = displayName): UserProfileFields = UserProfileFields(
    name = name,
    username = username.nonBlank(),
    tag = tag.nonBlank(),
    role = role.nonBlank(),
)

internal fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
