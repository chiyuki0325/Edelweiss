package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatAttachmentType
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.CustomEmojiToTextConfig
import ink.chyk.edelweiss.database.repos.MediaDescriptionRepository
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.slf4j.LoggerFactory

/** 平台侧提供的单个自定义表情元数据与按需下载器，供 [InboundMediaEnricher] 生成描述。 */
data class InboundCustomEmoji(
    val customEmojiId: String,
    val fallbackEmoji: String? = null,
    val isAnimated: Boolean = false,
    val isVideo: Boolean = false,
    val stickerSetName: String? = null,
    val download: suspend () -> ByteArray,
)

/**
 * 入站事件的媒体预处理协调器。
 *
 * 在消息落盘和进入投影之前：
 * - 将图片、贴纸、动图原字节写入全局 [MediaCache]（带 TTL，供后续取回原文件）；
 * - 按 chat 配置调用 [MediaDescriber] 补齐附件与正文 Custom Emoji 的文字描述，
 *   描述持久化在独立的 `media_descriptions` 表中，与原文件缓存分离；
 * - Custom Emoji 先批量查 `media_descriptions`，命中直接回填，未命中才向平台拉取元数据并按需下载。
 *
 * 单个附件或自定义表情下载、描述失败时记录日志并保留原元数据，不阻断整条消息入站。
 */
class InboundMediaEnricher(
    private val chats: Map<String, ChatConfig>,
    private val mediaCache: MediaCache,
    private val mediaDescriptions: MediaDescriptionRepository,
    private val mediaDescriber: MediaDescriber,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    private data class ResolvedCustomEmoji(
        val altText: String,
        val stickerSetName: String? = null,
    )

    suspend fun enrich(
        event: ChatEvent,
        resolveCustomEmojis: (suspend (Map<String, String>) -> Map<String, InboundCustomEmoji>)? = null,
        download: suspend (ChatAttachment) -> ByteArray,
    ): ChatEvent {
        val chatConfig = chats[event.chatId] ?: return event
        if (
            chatConfig.imageToText == null &&
            chatConfig.animationToText == null &&
            chatConfig.customEmojiToText == null
        ) {
            return event
        }

        return when (val payload = event.payload) {
            is ChatEventPayload.Message -> {
                if (payload.isSelfSent) return event
                val updatedAttachments = if (
                    payload.attachments.isNotEmpty() &&
                    (chatConfig.imageToText != null || chatConfig.animationToText != null)
                ) {
                    enrichAttachments(event.chatId, chatConfig, payload.attachments, download)
                } else {
                    payload.attachments
                }
                val updatedContent = enrichCustomEmojis(
                    chatId = event.chatId,
                    config = chatConfig.customEmojiToText,
                    content = payload.content,
                    resolveCustomEmojis = resolveCustomEmojis,
                )
                if (updatedAttachments === payload.attachments && updatedContent === payload.content) {
                    event
                } else {
                    event.copy(payload = payload.copy(content = updatedContent, attachments = updatedAttachments))
                }
            }

            is ChatEventPayload.Edit -> {
                val updatedAttachments = if (
                    payload.attachments.isNotEmpty() &&
                    (chatConfig.imageToText != null || chatConfig.animationToText != null)
                ) {
                    enrichAttachments(event.chatId, chatConfig, payload.attachments, download)
                } else {
                    payload.attachments
                }
                val updatedContent = enrichCustomEmojis(
                    chatId = event.chatId,
                    config = chatConfig.customEmojiToText,
                    content = payload.content,
                    resolveCustomEmojis = resolveCustomEmojis,
                )
                if (updatedAttachments === payload.attachments && updatedContent === payload.content) {
                    event
                } else {
                    event.copy(payload = payload.copy(content = updatedContent, attachments = updatedAttachments))
                }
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

        val cachedId = try {
            mediaCache.put(bytes, attachment.mimeType).value
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "MediaCache put failed during inbound enrichment: chatId={} type={} error={}",
                chatId, attachment.type, error.message ?: error::class.simpleName,
            )
            null
        }
        val sha256 = cachedId ?: MediaCache.sha256(bytes)
        val imageId = cachedId ?: attachment.imageId
        val animated = isAnimatedMedia(attachment, bytes)

        if (!attachment.altText.isNullOrBlank()) {
            return attachment.copy(
                imageId = imageId,
                animationHash = if (animated) sha256 else attachment.animationHash,
            )
        }

        val isSticker = attachment.type == ChatAttachmentType.STICKER
        return if (animated) {
            val animConfig = chatConfig.animationToText ?: return attachment.copy(imageId = imageId)
            val scene = if (isSticker) MediaDescriber.AnimationScene.STICKER else MediaDescriber.AnimationScene.ANIMATION
            val description = try {
                mediaDescriber.describeAnimation(
                    model = animConfig.model,
                    mimeType = attachment.mimeType,
                    maxFrames = animConfig.maxFrames,
                    framePixelBudget = animConfig.framePixelBudget,
                    scene = scene,
                    cacheKey = "animation_$sha256",
                    stickerSetName = attachment.stickerSetName,
                    fallbackEmoji = attachment.fallbackEmoji,
                    bytes = bytes,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Inbound animation description failed: chatId={} sha256={} error={}",
                    chatId, sha256, error.message ?: error::class.simpleName,
                )
                null
            }
            attachment.copy(
                imageId = imageId,
                altText = description?.text ?: attachment.altText,
                animationHash = sha256,
                stickerSetName = attachment.stickerSetName ?: description?.stickerSetName,
            )
        } else {
            val imageConfig = chatConfig.imageToText ?: return attachment.copy(imageId = imageId)
            val scene = if (isSticker) MediaDescriber.ImageScene.STICKER else MediaDescriber.ImageScene.IMAGE
            val cacheKey = if (isSticker) "sticker_$sha256" else "img_$sha256"
            val description = try {
                mediaDescriber.describeImage(
                    model = imageConfig.model,
                    detail = ImageDetail.LOW,
                    pixelBudget = imageConfig.pixelBudget,
                    scene = scene,
                    cacheKey = cacheKey,
                    stickerSetName = attachment.stickerSetName,
                    fallbackEmoji = attachment.fallbackEmoji,
                    bytes = bytes,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Inbound image description failed: chatId={} sha256={} error={}",
                    chatId, sha256, error.message ?: error::class.simpleName,
                )
                null
            }
            attachment.copy(
                imageId = imageId,
                altText = description?.text ?: attachment.altText,
                stickerSetName = attachment.stickerSetName ?: description?.stickerSetName,
            )
        }
    }

    private suspend fun enrichCustomEmojis(
        chatId: String,
        config: CustomEmojiToTextConfig?,
        content: List<ChatContent>,
        resolveCustomEmojis: (suspend (Map<String, String>) -> Map<String, InboundCustomEmoji>)?,
    ): List<ChatContent> {
        if (config == null || content.isEmpty()) return content

        val unresolved = LinkedHashMap<String, String>()
        collectUnresolvedCustomEmojis(content, unresolved)
        if (unresolved.isEmpty()) return content

        // 先按 customEmojiId 批量查永久描述表，命中后直接省掉平台贴纸查询和文件下载。
        val cacheKeyByEmojiId = unresolved.keys.associateWith { "emoji_$it" }
        val cachedRows = mediaDescriptions.getAll(cacheKeyByEmojiId.values)
        val resolved = LinkedHashMap<String, ResolvedCustomEmoji>()
        for ((emojiId, cacheKey) in cacheKeyByEmojiId) {
            val row = cachedRows[cacheKey] ?: continue
            val text = row.altText.trim()
            if (text.isNotEmpty()) {
                resolved[emojiId] = ResolvedCustomEmoji(
                    altText = text,
                    stickerSetName = row.stickerSetName,
                )
            }
        }
        val errors = HashMap<String, String>()

        val uncached = unresolved.filterKeys { it !in resolved }
        if (uncached.isNotEmpty() && resolveCustomEmojis != null) {
            val sources = try {
                resolveCustomEmojis(uncached)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Inbound custom emoji metadata fetch failed: chatId={} count={} error={}",
                    chatId, uncached.size, error.message ?: error::class.simpleName,
                )
                emptyMap()
            }
            for ((emojiId, source) in sources) {
                val cacheKey = "emoji_$emojiId"
                val setName = source.stickerSetName?.takeIf { it.isNotBlank() }
                val fallback = source.fallbackEmoji?.takeIf { it.isNotBlank() }
                    ?: unresolved[emojiId]?.takeIf { it.isNotBlank() }
                try {
                    val description = if (source.isAnimated || source.isVideo) {
                        val mimeType = if (source.isAnimated) "application/x-tgsticker" else "video/webm"
                        mediaDescriber.describeAnimation(
                            model = config.model,
                            mimeType = mimeType,
                            maxFrames = config.maxFrames,
                            framePixelBudget = config.framePixelBudget,
                            scene = MediaDescriber.AnimationScene.CUSTOM_EMOJI,
                            cacheKey = cacheKey,
                            stickerSetName = setName,
                            fallbackEmoji = fallback,
                            loadBytes = source.download,
                        )
                    } else {
                        mediaDescriber.describeImage(
                            model = config.model,
                            detail = ImageDetail.LOW,
                            pixelBudget = config.framePixelBudget,
                            scene = MediaDescriber.ImageScene.CUSTOM_EMOJI,
                            cacheKey = cacheKey,
                            stickerSetName = setName,
                            fallbackEmoji = fallback,
                            loadBytes = source.download,
                        )
                    }
                    if (description != null) {
                        resolved[emojiId] = ResolvedCustomEmoji(
                            altText = description.text,
                            stickerSetName = description.stickerSetName ?: setName,
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val reason = error.message ?: error::class.simpleName ?: "Unknown error"
                    errors[emojiId] = reason
                    logger.warn(
                        "Inbound custom emoji description failed: chatId={} customEmojiId={} error={}",
                        chatId, emojiId, reason,
                    )
                }
            }
        }

        if (resolved.isEmpty() && errors.isEmpty()) return content
        return applyCustomEmojiDescriptions(content, resolved, errors)
    }

    private fun collectUnresolvedCustomEmojis(
        nodes: List<ChatContent>,
        out: MutableMap<String, String>,
    ) {
        for (node in nodes) {
            when (node) {
                is ChatContent.CustomEmoji -> {
                    if (node.altText.isNullOrBlank()) {
                        val fallback = node.children.plainText()
                        val existing = out[node.customEmojiId]
                        if (existing == null || (existing.isBlank() && fallback.isNotBlank())) {
                            out[node.customEmojiId] = fallback
                        }
                    }
                    collectUnresolvedCustomEmojis(node.children, out)
                }

                is ChatContent.Bold -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Italic -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Underline -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Strikethrough -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Spoiler -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Blockquote -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Link -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Mention -> collectUnresolvedCustomEmojis(node.children, out)
                is ChatContent.Forward -> node.messages.forEach { collectUnresolvedCustomEmojis(it.content, out) }
                else -> Unit
            }
        }
    }

    private fun applyCustomEmojiDescriptions(
        nodes: List<ChatContent>,
        resolved: Map<String, ResolvedCustomEmoji>,
        errors: Map<String, String>,
    ): List<ChatContent> = nodes.map { node ->
        when (node) {
            is ChatContent.CustomEmoji -> {
                val updatedChildren = applyCustomEmojiDescriptions(node.children, resolved, errors)
                if (!node.altText.isNullOrBlank()) {
                    node.copy(children = updatedChildren)
                } else {
                    val desc = resolved[node.customEmojiId]
                    val error = errors[node.customEmojiId]
                    when {
                        desc != null -> node.copy(
                            children = updatedChildren,
                            altText = desc.altText,
                            altTextError = null,
                            stickerSetName = desc.stickerSetName ?: node.stickerSetName,
                        )

                        error != null -> node.copy(
                            children = updatedChildren,
                            altTextError = error,
                        )

                        else -> node.copy(children = updatedChildren)
                    }
                }
            }

            is ChatContent.Bold -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Italic -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Underline -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Strikethrough -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Spoiler -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Blockquote -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Link -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Mention -> node.copy(children = applyCustomEmojiDescriptions(node.children, resolved, errors))
            is ChatContent.Forward -> node.copy(
                messages = node.messages.map {
                    it.copy(content = applyCustomEmojiDescriptions(it.content, resolved, errors))
                },
            )

            else -> node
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
