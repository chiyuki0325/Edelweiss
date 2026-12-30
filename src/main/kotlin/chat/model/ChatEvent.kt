package ink.chyk.edelweiss.chat.model

import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * 平台转换后的对话事件，供归档和投影使用。
 * 一条消息后续的编辑、撤回和反应会产生各自的事件，通过chatId和消息ID关联。
 */
@Serializable
data class ChatEvent(
    // telegram:-100xxx
    // onebot:xxx
    // onebot:private:xxx
    // qqbot:group:xxx
    // qqbot:c2c:xxx
    val chatId: String,
    val receivedAt: Instant, // Kotlin收到平台帧的时间，早于成员信息等异步补全操作
    val occurredAt: Instant, // 平台提供的事件发生时间；编辑事件使用编辑时间，平台缺失时间时可回退到接收时间
    val payload: ChatEventPayload,
)

@Serializable
sealed interface ChatEventPayload {
    @Serializable
    @SerialName("message")
    data class Message(
        val messageId: String, // 平台原始ID，和chatId一起定位消息
        val content: List<ChatContent>,
        val sender: ChatUser? = null,
        val attachments: List<ChatAttachment?> = emptyList(),
        val replyToMessageId: String? = null,
        val replyQuoteText: String? = null,
        val forwardInfo: ChatForwardInfo? = null,
        val isMyself: Boolean = false, // 发送者是当前适配器使用的身份；Telegram中指Bot而不是旁观的UserBot
        // Telegram由桥接端主动发送入口标记；OneBot由自身message_sent事件标记。
        val isSelfSent: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
        /** 入站适配器对可选资料字段的三态观测；归档前合并到 sender，档案只保留合并后的资料。 */
        @Transient
        val senderObservation: SenderObservation? = null,
    ) : ChatEventPayload

    @Serializable
    @SerialName("blocked_message")
    data class BlockedMessage(
        val messageId: String,
    ) : ChatEventPayload

    @Serializable
    @SerialName("edit")
    data class Edit(
        val messageId: String,
        val content: List<ChatContent>,
        val attachments: List<ChatAttachment?>,
        val sender: ChatUser? = null,
        @Transient
        val senderObservation: SenderObservation? = null,
    ) : ChatEventPayload

    @Serializable
    @SerialName("delete")
    data class Delete(
        val messageId: String,
    ) : ChatEventPayload

    @Serializable
    @SerialName("reaction")
    data class Reaction(
        val messageId: String,
        val emoji: String,
        val count: Int, // 当前Telegram入口提供数量增量：添加为+1，撤销为-1
        val sender: ChatUser? = null,
    ) : ChatEventPayload

    @Serializable
    @SerialName("service")
    data class Service(
        val action: ChatServiceAction,
        val actor: ChatUser? = null,
    ) : ChatEventPayload
}

/** 平台提供的用户身份和展示名；id保留平台原始值，跨平台使用时需要结合chat所属平台。 */
@Serializable
data class ChatUser(
    val id: String,
    val displayName: String,
    val isBot: Boolean,
    val username: String? = null,
    val tag: String? = null,
    val role: String? = null,
)

/** 入站可选资料字段的三态观测值，只在内存边界区分「未观测」与「明确为空」。 */
sealed interface Observed<out T> {
    data object Unknown : Observed<Nothing>
    data class Known<out T>(val value: T) : Observed<T>
}

internal fun ChatUser.mergeObservation(
    previous: ChatUser?,
    observation: SenderObservation?,
): ChatUser {
    if (observation == null) return this
    val resolvedTag = when (val observed = observation.tag) {
        Observed.Unknown -> previous?.tag
        is Observed.Known -> observed.value
    }
    val resolvedRole = when (val observed = observation.role) {
        Observed.Unknown -> previous?.role
        is Observed.Known -> observed.value
    }
    return if (resolvedTag == tag && resolvedRole == role) this else copy(tag = resolvedTag, role = resolvedRole)
}

/** 单条入站消息对发送者可选资料字段的观测结果；未显式给出的字段默认 [Observed.Unknown]。 */
data class SenderObservation(
    val tag: Observed<String?> = Observed.Unknown,
    val role: Observed<String?> = Observed.Unknown,
)

/** 当前消息的转发来源；匿名或隐藏来源的转发可能只提供senderName。 */
@Serializable
data class ChatForwardInfo(
    val fromUserId: String? = null,
    val fromChatId: String? = null,
    val sender: ChatUser? = null,
    val senderName: String? = null,
    val forwardedAt: Instant? = null,
)
