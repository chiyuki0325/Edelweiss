package ink.chyk.edelweiss.chat.model

import kotlin.time.Duration
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 收到的附件描述，随消息事件持久化。
 *
 * 平台未提供的元数据保留为null。下载时使用平台引用，该引用可能过期。
 */
@Serializable
data class ChatAttachment(
    val type: ChatAttachmentType,
    val mimeType: String? = null,
    val fileName: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val duration: Duration? = null,
    val stickerSetId: String? = null,
    val stickerSetName: String? = null,
    val fallbackEmoji: String? = null,
    val altText: String? = null,
    // 归档后填入，为附件内容的sha256，即MediaCache的键；有值不代表字节仍在缓存里。
    val mediaId: String? = null,
    // 平台下载引用。若有 mediaKey，投影按该键匹配同一消息不同版本的媒体。
    val fileRef: JsonObject? = null,
    val hasSpoiler: Boolean = false,
) {
    internal val mediaKey get() = fileRef?.get("mediaKey")
}

@Serializable
enum class ChatAttachmentType {
    @SerialName("photo")
    PHOTO,
    @SerialName("sticker")
    STICKER,
    @SerialName("animation")
    ANIMATION,
    @SerialName("video")
    VIDEO,
    @SerialName("video_note")
    VIDEO_NOTE,
    @SerialName("audio")
    AUDIO,
    @SerialName("voice")
    VOICE,
    @SerialName("document")
    DOCUMENT,
}
