package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class TelegramEntity(
    val type: String,
    val offset: Int,
    val length: Int,
    val url: String? = null,
    val language: String? = null,
    val userId: String? = null,
    val customEmojiId: String? = null,
    val attachmentIndex: Int? = null,
)

@Serializable
data class TelegramAttachment(
    val type: ChatAttachmentType,
    val fileSize: Long? = null,
    val fileName: String? = null,
    val mimeType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val duration: Double? = null,
    val stickerSetId: String? = null,
    val stickerSetName: String? = null,
    val fallbackEmoji: String? = null,
    val hasSpoiler: Boolean = false,
    val mediaKey: String? = null,
)

@Serializable
data class TelegramForwardInfo(
    val fromUserId: String? = null,
    val fromChatId: String? = null,
    val senderName: String? = null,
    val dateMs: Long,
)

@Serializable
data class TelegramMessage(
    val chatId: String,
    val messageId: String,
    val dateMs: Long,
    val editDateMs: Long? = null,
    val text: String,
    /** 保留原始 JSON 对象，供映射层区分「缺键（未观测）」与 `null`（明确为空）。 */
    val sender: JsonObject? = null,
    val entities: List<TelegramEntity> = emptyList(),
    val attachments: List<TelegramAttachment> = emptyList(),
    val replyToMessageId: String? = null,
    val replyQuoteText: String? = null,
    val forwardInfo: TelegramForwardInfo? = null,
    val linkPreview: ChatContent.LinkPreview? = null,
    val service: ChatServiceAction? = null,
    val isMyself: Boolean = false,
    val isSelfSent: Boolean = false,
    val isAssociatedChannelPost: Boolean = false,
)

@Serializable
data class TelegramTyping(
    val chatId: String,
    val userId: String,
)

@Serializable
data class TelegramCustomEmojiSticker(
    val customEmojiId: String,
    val fileId: String,
    val isAnimated: Boolean = false,
    val isVideo: Boolean = false,
    val emoji: String? = null,
    val setName: String? = null,
    val setTitle: String? = null,
)
