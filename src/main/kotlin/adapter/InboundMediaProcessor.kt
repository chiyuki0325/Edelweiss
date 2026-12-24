package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.CustomEmojiToTextConfig
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository
import ink.chyk.edelweiss.media.visionAgentId
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.slf4j.LoggerFactory

/** 平台侧提供的单个自定义表情元数据与按需下载器，供 [InboundMediaProcessor] 生成描述。 */
data class InboundCustomEmoji(
    val customEmojiId: String,
    val fallbackEmoji: String? = null,
    val isAnimated: Boolean = false,
    val isVideo: Boolean = false,
    val stickerSetName: String? = null,
    val download: suspend () -> ByteArray,
)

/**
 * 入站归档的体积上限。
 *
 * 入站是同步等归档的，大文件留到模型真要的时候由 `download_attachment` 按需去取，入站不为它让路。
 * 拿不到大小的附件照常归档。
 */
internal const val INBOUND_ARCHIVE_SIZE_LIMIT = 20L * 1024 * 1024

/**
 * 入站事件的媒体预处理协调器。
 *
 * 在消息落盘和进入投影之前：
 * - 下载带平台引用的附件，把原字节写入全局 [MediaCache]（带 TTL，供后续取回原文件），sha256 记到 `mediaId`；
 * - 按 chat 配置调用 [MediaDescriber] 补齐附件与正文 Custom Emoji 的文字描述，
 *   描述持久化在独立的 `media_descriptions` 表中，与原文件缓存分离；
 * - Custom Emoji 先批量查 `media_descriptions`，命中直接回填，未命中才向平台拉取元数据并按需下载。
 *
 * 归档与识图解耦：归档不看 chat 的识图配置，归档范围由各平台 client 用 [process] 的 `archive` 参数声明。
 * 单个附件或自定义表情下载、描述失败时记录日志并保留原元数据，不阻断整条消息入站。
 */
class InboundMediaProcessor(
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

    /**
     * 一次归档的结果：已替换好附件字段的事件，以及每个附件当场下载到的字节（没下载就是 null）。
     *
     * 字节留在这里是为了让识图直接复用，不必再从缓存或平台取一次；顺序与附件列表一致。
     */
    private class ArchivedEvent(val event: ChatEvent, val bytes: List<ByteArray?>)

    /**
     * @param archive 该附件是否需要入站归档；由各平台决定哪些附件事后还有可靠坐标。
     */
    suspend fun process(
        event: ChatEvent,
        archive: (ChatAttachment) -> Boolean,
        resolveCustomEmojis: (suspend (Map<String, String>) -> Map<String, InboundCustomEmoji>)? = null,
        download: suspend (ChatAttachment) -> ByteArray,
    ): ChatEvent {
        val archived = archive(event, archive, download)
        val chatConfig = chats[event.chatId] ?: return archived.event
        return describe(archived, chatConfig, resolveCustomEmojis)
    }

    //region 归档

    /**
     * 把带平台引用的附件字节存进 [MediaCache] 并记下 sha256。
     *
     * 归档本质上是临时的：字节按 TTL 清理，平台引用才是长期的坐标，所以归档成功后也保留它，
     * 缓存被清理后还要靠它回平台再取一次。
     */
    private suspend fun archive(
        event: ChatEvent,
        policy: (ChatAttachment) -> Boolean,
        download: suspend (ChatAttachment) -> ByteArray,
    ): ArchivedEvent {
        val payload = event.payload
        val attachments = when (payload) {
            is ChatEventPayload.Message -> {
                if (payload.isSelfSent) return ArchivedEvent(event, emptyList())
                payload.attachments
            }

            is ChatEventPayload.Edit -> payload.attachments
            else -> return ArchivedEvent(event, emptyList())
        }
        val archived = archiveAll(event.chatId, attachments, policy, download)
        val updated = archived.map { it.attachment }
        val updatedPayload = when (payload) {
            is ChatEventPayload.Message -> payload.copy(attachments = updated)
            is ChatEventPayload.Edit -> payload.copy(attachments = updated)
        }
        return ArchivedEvent(event.copy(payload = updatedPayload), archived.map { it.bytes })
    }

    private suspend fun archiveAll(
        chatId: String,
        attachments: List<ChatAttachment?>,
        policy: (ChatAttachment) -> Boolean,
        download: suspend (ChatAttachment) -> ByteArray,
    ): List<Archived> = attachments.map { attachment ->
        if (attachment?.fileRef == null || !policy(attachment)) Archived(attachment, null)
        else archiveSingle(chatId, attachment, download)
    }

    private class Archived(val attachment: ChatAttachment?, val bytes: ByteArray?)

    private suspend fun archiveSingle(
        chatId: String,
        attachment: ChatAttachment,
        download: suspend (ChatAttachment) -> ByteArray,
    ): Archived {
        if (attachment.fileRef == null) return Archived(attachment, null)
        val bytes = try {
            download(attachment).takeIf { it.isNotEmpty() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "Inbound media download failed: chatId={} type={} error={}",
                chatId, attachment.type, error.message ?: error::class.simpleName,
            )
            null
        } ?: return Archived(attachment, null)

        // 写缓存失败时内存里还有字节，识图照常进行，只是之后要回平台取。
        try {
            val id = mediaCache.put(bytes)
            return Archived(attachment.copy(mediaId = id.value), bytes)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "MediaCache put failed during inbound archiving: chatId={} type={} error={}",
                chatId, attachment.type, error.message ?: error::class.simpleName,
            )
            return Archived(attachment, bytes)
        }
    }

    //endregion

    //region 文字描述

    private suspend fun describe(
        archived: ArchivedEvent,
        chatConfig: ChatConfig,
        resolveCustomEmojis: (suspend (Map<String, String>) -> Map<String, InboundCustomEmoji>)?,
    ): ChatEvent {
        val event = archived.event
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
                    describeAttachments(event.chatId, chatConfig, payload.attachments, archived.bytes)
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
                    describeAttachments(event.chatId, chatConfig, payload.attachments, archived.bytes)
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

    /**
     * 给附件补文字描述。
     *
     * 字节一律来自归档那一步：没归档成功的附件没有字节，也就没有描述。
     */
    private suspend fun describeAttachments(
        chatId: String,
        chatConfig: ChatConfig,
        attachments: List<ChatAttachment?>,
        archivedBytes: List<ByteArray?>,
    ): List<ChatAttachment?> = attachments.mapIndexed { index, attachment ->
        attachment?.let { describeSingle(chatId, chatConfig, it, archivedBytes.getOrNull(index)) }
    }

    private suspend fun describeSingle(
        chatId: String,
        chatConfig: ChatConfig,
        attachment: ChatAttachment,
        archivedBytes: ByteArray?,
    ): ChatAttachment {
        if (!attachment.altText.isNullOrBlank()) return attachment
        if (attachment.type !in VISUAL_ATTACHMENT_TYPES) return attachment

        // 元数据已经明确是动图（类型或 mime），但该 chat 未启用 animationToText 时不取字节。
        if (isDefinitelyAnimatedByMetadata(attachment) && chatConfig.animationToText == null) {
            return attachment
        }

        val bytes = archivedBytes ?: return attachment
        if (bytes.isEmpty()) return attachment

        // 描述缓存按内容 sha256 建键，与归档无关；这里不写 media_cache，归档范围只由平台的 archive 谓词决定。
        val sha256 = attachment.mediaId ?: MediaCache.sha256(bytes)
        val animated = isAnimatedMedia(attachment, bytes)
        val isSticker = attachment.type == ChatAttachmentType.STICKER
        return if (animated) {
            val animConfig = chatConfig.animationToText ?: return attachment
            val scene = if (isSticker) MediaDescriber.AnimationScene.STICKER else MediaDescriber.AnimationScene.ANIMATION
            val description = try {
                mediaDescriber.describeAnimation(
                    model = animConfig.model,
                    chatId = chatId,
                    agentId = visionAgentId(chatId, "animation_$sha256"),
                    retain = false,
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
                altText = description?.text ?: attachment.altText,
                stickerSetName = attachment.stickerSetName ?: description?.stickerSetName,
            )
        } else {
            val imageConfig = chatConfig.imageToText ?: return attachment
            val scene = if (isSticker) MediaDescriber.ImageScene.STICKER else MediaDescriber.ImageScene.IMAGE
            val cacheKey = if (isSticker) "sticker_$sha256" else "img_$sha256"
            val description = try {
                mediaDescriber.describeImage(
                    model = imageConfig.model,
                    chatId = chatId,
                    agentId = visionAgentId(chatId, cacheKey),
                    // 普通静图留着会话供 read_image / ask_about_image 追问；贴纸跑完即扔。
                    retain = !isSticker,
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
                            chatId = chatId,
                            agentId = visionAgentId(chatId, cacheKey),
                            retain = false,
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
                            chatId = chatId,
                            agentId = visionAgentId(chatId, cacheKey),
                            retain = false,
                            detail = ImageDetail.LOW,
                            pixelBudget = config.framePixelBudget,
                            scene = MediaDescriber.ImageScene.CUSTOM_EMOJI,
                            cacheKey = cacheKey,
                            stickerSetName = setName,
                            fallbackEmoji = fallback,
                            loadBytes = source.download,
                        )
                    }
                    resolved[emojiId] = ResolvedCustomEmoji(
                        altText = description.text,
                        stickerSetName = description.stickerSetName ?: setName,
                    )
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
     * 元数据缺失时先识别 TGS 和 WebM 的文件头，再由 Skiko 判断 GIF 等图片的帧数。
     */
    private fun isAnimatedMedia(attachment: ChatAttachment, bytes: ByteArray): Boolean {
        if (attachment.type in ANIMATED_ATTACHMENT_TYPES) return true
        val mime = attachment.mimeType?.lowercase()
        if (mime != null && (mime.startsWith("video/") || mime == "application/x-tgsticker")) return true
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) return true
        if (bytes.size >= EBML_HEADER.size && EBML_HEADER.indices.all { bytes[it] == EBML_HEADER[it] }) return true
        return runCatching {
            Data.makeFromBytes(bytes).use { data ->
                Codec.makeFromData(data).use { codec -> codec.frameCount > 1 }
            }
        }.getOrDefault(false)
    }

    private companion object {
        val EBML_HEADER = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())
        val VISUAL_ATTACHMENT_TYPES = setOf(
            ChatAttachmentType.PHOTO,
            ChatAttachmentType.STICKER,
            ChatAttachmentType.ANIMATION,
        )
        val ANIMATED_ATTACHMENT_TYPES = setOf(
            ChatAttachmentType.ANIMATION,
        )
    }
}
