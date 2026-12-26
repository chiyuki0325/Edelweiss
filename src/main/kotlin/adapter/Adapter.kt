package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatUser
import java.io.InputStream
import kotlinx.serialization.Serializable

/**
 * Adapter接口定义了与不同IM平台交互的通用方法。
 * 同一平台的多个Adapter共用平台Client及其连接、联系人缓存。
 */
interface Adapter {
    val client: PlatformClient
    val chatId: String
    suspend fun getMe(): ChatUser
    suspend fun getTitle(): String
    suspend fun sendMessage(message: OutgoingMessage): MessageId
    suspend fun downloadMedia(attachment: ChatAttachment): ByteArray
}

/**
 * 发送成功后返回的平台消息ID，可用于后续回复或设置反应；一次发送产生多条消息时返回第一条的ID。
 */
typealias MessageId = String

/**
 * 一次send_message工具调用表达的完整发送内容，正文、回复目标和附件一起交给平台处理。
 * Telegram将正文作为首个附件的caption，多附件按顺序发送；OneBot将正文和附件组合成一条消息。
 * 多附件中途失败时可能已有部分发送成功，整体重试会重复发送这些消息。
 *
 * TODO：当前为临时设计，后续可能调整。
 */
data class OutgoingMessage(
    val text: String = "",
    val replyToMessageId: String? = null, // 当前chat内被回复消息的平台原始ID
    val attachments: List<OutgoingAttachment> = emptyList(),
    val disableLinkPreview: Boolean = false,
) {
    init {
        require(text.isNotBlank() || attachments.isNotEmpty()) { "Message must contain text or attachments" }
    }
}

/**
 * 工具执行层将工作区文件路径解析为可读取来源，平台Client在上传时打开并关闭文件流。
 * 来源可以来自本机或隔离工作区，路径不要求在平台进程中可见。
 */
data class OutgoingAttachment(
    val type: OutgoingMediaType,
    val source: AttachmentSource,
    val fileName: String? = null, // 接收端展示的文件名，不是本地文件路径
)

fun interface AttachmentSource {
    fun openStream(): InputStream
}

/** 媒体/附件类型；例如语音分别映射为Telegram的voice和OneBot的record。 */
enum class OutgoingMediaType {
    IMAGE, VIDEO, VOICE, FILE, AUDIO, ANIMATION, VIDEO_NOTE,
}

// 通过组合接口表达不同IM的扩展能力
// 如TG支持历史消息查询、反应和输入状态，OneBot支持历史消息查询

interface HistoryAdapter : Adapter {
    suspend fun getHistory(limit: Int = 20, beforeMessageId: String? = null): List<ChatEvent>
}

interface MessageEditAdapter : Adapter {
    suspend fun editMessage(messageId: MessageId, text: String): MessageEditResult
}

@Serializable
data class MessageEditResult(
    val editedAtMs: Long? = null,
    val unchanged: Boolean = false,
)

interface ReactionAdapter : Adapter {
    fun normalizeReactionEmoji(emoji: String): String = emoji

    suspend fun sendReaction(messageId: String, emoji: String)

    /** 当前 chat 允许的普通 emoji reaction；由平台侧查询，不含自定义或付费 reaction。 */
    suspend fun availableReactionEmojis(): List<String>
}

interface TypingAdapter : Adapter {
    suspend fun sendTyping()
}

/**
 * 平台只在特定条件下推送输入状态（例如要求账号在线且已读）时，
 * 调用方在等待对方把话说完期间显式开启轮询，其余时间关闭。
 */
interface TypingPollAdapter : Adapter {
    /** 非阻塞：平台侧自行管理轮询生命周期，启停失败不影响聊天调度。 */
    fun setTypingPoll(enabled: Boolean)
}

/** 一页 Instant View 里出现的一张照片；[token] 是内容中的临时占位，Kotlin 侧换成持久化的 image_id。 */
@Serializable
data class InstantViewPhoto(
    val token: String,
    val photoId: String,
)

/** 一页 Instant View 渲染出的内容，[title] 在平台没给出标题时为 null，[photos] 只列实际渲染出的照片。 */
@Serializable
data class InstantViewPage(
    val title: String? = null,
    val content: String,
    val photos: List<InstantViewPhoto> = emptyList(),
)

interface InstantViewAdapter : Adapter {
    /** 取该地址的 Instant View 页面；平台没有这个地址的 Instant View 时返回 null。 */
    suspend fun fetchInstantView(url: String): InstantViewPage?

    /** 按页面地址与照片 ID 重新取 Instant View 并下载原图字节。 */
    suspend fun downloadInstantViewPhoto(pageUrl: String, photoId: String): ByteArray
}
