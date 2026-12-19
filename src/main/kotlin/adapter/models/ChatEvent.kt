package ink.chyk.edelweiss.adapter.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * 平台转换后的对话事件，也是事件仓库保存和消费者接收的单位。
 * 一条消息后续的编辑、撤回和反应会产生各自的事件，通过chatId和消息ID关联。
 */
@Serializable
data class ChatEvent(
    // telegram:-100xxx
    // onebot:xxx
    // onebot:private:xxx
    val chatId: String,
    val receivedAt: Instant, // Kotlin收到平台帧的时间，早于成员信息等异步补全操作
    val occurredAt: Instant, // 平台提供的事件发生时间；编辑事件使用编辑时间，平台缺失时间时可回退到接收时间
    val payload: ChatEventPayload,
)

/** messageSeq 只在本次投影新增普通消息时有值，供提交后的聊天通知使用。 */
data class StoredChatEvent(
    val id: Long,
    val event: ChatEvent,
    val messageSeq: Long?,
)

@Serializable
sealed interface ChatEventPayload {
    @Serializable
    @SerialName("message")
    data class Message(
        val messageId: String, // 平台原始ID，和chatId一起定位消息
        val content: List<ChatContent>,
        val sender: ChatUser? = null,
        val attachments: List<ChatAttachment> = emptyList(),
        val replyToMessageId: String? = null,
        val replyQuoteText: String? = null,
        val forwardInfo: ChatForwardInfo? = null,
        val isMyself: Boolean = false, // 发送者是当前适配器使用的身份；Telegram中指Bot而不是旁观的UserBot
        // Telegram由桥接端主动发送入口标记；OneBot由自身message_sent事件标记。
        val isSelfSent: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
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
        val attachments: List<ChatAttachment>,
        val sender: ChatUser? = null,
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
