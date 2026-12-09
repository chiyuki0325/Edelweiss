package ink.chyk.edelweiss.adapter.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration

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
    val thumbnailWebp: String? = null,
    val animationHash: String? = null,
    val stickerSetId: String? = null,
    val stickerSetName: String? = null,
    val fallbackEmoji: String? = null,
    val altText: String? = null,
    val imageId: String? = null,
    // 平台下载引用；Telegram形如telegram:-100123/456，OneBot通常是消息段中的file或url。
    val fileRef: String? = null,
    val hasSpoiler: Boolean = false,
)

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
