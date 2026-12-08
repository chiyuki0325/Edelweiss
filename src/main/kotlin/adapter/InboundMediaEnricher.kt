package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatAttachmentType
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.media.AnimationDescriber
import ink.chyk.edelweiss.media.ImageDescriber
import ink.chyk.edelweiss.media.MediaCache
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.slf4j.LoggerFactory

/**
 * 入站事件的媒体预处理：在消息落盘和进入投影之前，下载图片/动图原字节写入全局 [MediaCache]，
 * 并按 chat 配置调用 [ImageDescriber] 或 [AnimationDescriber] 补齐 `imageId` 和 `altText`。
 *
 * 单个附件下载或描述失败时记录日志并保留原元数据（或已落库的 `imageId`），不阻断整条消息入站。
 */
class InboundMediaEnricher(
    private val chats: Map<String, ChatConfig>,
    private val mediaCache: MediaCache,
    private val imageDescriber: ImageDescriber,
    private val animationDescriber: AnimationDescriber,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun enrich(
        event: ChatEvent,
        download: suspend (ChatAttachment) -> ByteArray,
    ): ChatEvent {
        val chatConfig = chats[event.chatId] ?: return event
        if (chatConfig.imageToText == null && chatConfig.animationToText == null) return event

        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> {
                if (payload.isSelfSent || payload.attachments.isEmpty()) return event
                val updated = enrichAttachments(event.chatId, chatConfig, payload.attachments, download)
                event.copy(payload = payload.copy(attachments = updated))
            }

            is ChatEventPayload.Edit -> {
                if (payload.attachments.isEmpty()) return event
                val updated = enrichAttachments(event.chatId, chatConfig, payload.attachments, download)
                event.copy(payload = payload.copy(attachments = updated))
            }

            else -> event
        }
    }

    private suspend fun enrichAttachments(
        chatId: String,
        chatConfig: ChatConfig,
        attachments: List<ChatAttachment>,
        download: suspend (ChatAttachment) -> ByteArray,
    ): List<ChatAttachment> = attachments.map { attachment ->
        enrichSingle(chatId, chatConfig, attachment, download)
    }

    private suspend fun enrichSingle(
        chatId: String,
        chatConfig: ChatConfig,
        attachment: ChatAttachment,
        download: suspend (ChatAttachment) -> ByteArray,
    ): ChatAttachment {
        if (!attachment.altText.isNullOrBlank() && !attachment.imageId.isNullOrBlank()) return attachment
        if (attachment.fileRef.isNullOrBlank()) return attachment
        if (attachment.type !in VISUAL_ATTACHMENT_TYPES) return attachment

        // 元数据已经明确是动图/视频，但该 chat 未启用 animationToText 时直接跳过下载。
        if (isDefinitelyAnimatedByMetadata(attachment) && chatConfig.animationToText == null) {
            return attachment
        }

        val bytes = try {
            download(attachment)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "Inbound media download failed: chatId={} type={} error={}",
                chatId, attachment.type, error.message ?: error::class.simpleName,
            )
            return attachment
        }
        if (bytes.isEmpty()) return attachment

        val mediaId = try {
            mediaCache.put(bytes, attachment.mimeType)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "MediaCache put failed during inbound enrichment: chatId={} type={} error={}",
                chatId, attachment.type, error.message ?: error::class.simpleName,
            )
            return attachment
        }

        val animated = isAnimatedMedia(attachment, bytes)
        return if (animated) {
            val animConfig = chatConfig.animationToText ?: return attachment.copy(imageId = mediaId.value)
            val description = try {
                animationDescriber.describe(
                    bytes = bytes,
                    model = animConfig.model,
                    mimeType = attachment.mimeType,
                    maxFrames = animConfig.maxFrames,
                    framePixelBudget = animConfig.framePixelBudget,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Inbound animation description failed: chatId={} mediaId={} error={}",
                    chatId, mediaId.value, error.message ?: error::class.simpleName,
                )
                null
            }
            attachment.copy(
                imageId = mediaId.value,
                altText = description?.text ?: attachment.altText,
                animationHash = mediaId.value,
            )
        } else {
            val imageConfig = chatConfig.imageToText ?: return attachment.copy(imageId = mediaId.value)
            val description = try {
                imageDescriber.describe(
                    bytes = bytes,
                    model = imageConfig.model,
                    mimeType = attachment.mimeType,
                    detail = ImageDetail.LOW,
                    pixelBudget = imageConfig.pixelBudget,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Inbound image description failed: chatId={} mediaId={} error={}",
                    chatId, mediaId.value, error.message ?: error::class.simpleName,
                )
                null
            }
            attachment.copy(
                imageId = mediaId.value,
                altText = description?.text ?: attachment.altText,
            )
        }
    }

    private fun isDefinitelyAnimatedByMetadata(attachment: ChatAttachment): Boolean {
        if (attachment.type in ANIMATED_ATTACHMENT_TYPES) return true
        val mime = attachment.mimeType?.lowercase() ?: return false
        return mime.startsWith("video/") || mime == "application/x-tgsticker" || mime == "image/gif"
    }

    /**
     * 结合元数据与实际字节判断是否为动图/视频。
     *
     * OneBot 会把 GIF 表情包也按 `image`（PHOTO/STICKER）上报且常缺失 mimeType，
     * 因此需要检查 gzip（.tgs）魔数以及 Skiko Codec 帧数来准确分流。
     */
    private fun isAnimatedMedia(attachment: ChatAttachment, bytes: ByteArray): Boolean {
        if (attachment.type in ANIMATED_ATTACHMENT_TYPES) return true
        val mime = attachment.mimeType?.lowercase()
        if (mime != null && (mime.startsWith("video/") || mime == "application/x-tgsticker")) return true
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) return true
        return runCatching {
            Data.makeFromBytes(bytes).use { data ->
                Codec.makeFromData(data).use { codec -> codec.frameCount > 1 }
            }
        }.getOrDefault(false)
    }

    private companion object {
        val VISUAL_ATTACHMENT_TYPES = setOf(
            ChatAttachmentType.PHOTO,
            ChatAttachmentType.STICKER,
            ChatAttachmentType.ANIMATION,
            ChatAttachmentType.VIDEO,
            ChatAttachmentType.VIDEO_NOTE,
        )
        val ANIMATED_ATTACHMENT_TYPES = setOf(
            ChatAttachmentType.ANIMATION,
            ChatAttachmentType.VIDEO,
            ChatAttachmentType.VIDEO_NOTE,
        )
    }
}
