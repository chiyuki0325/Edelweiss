package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.adapter.AttachmentSource
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.INBOUND_ARCHIVE_SIZE_LIMIT
import ink.chyk.edelweiss.adapter.InboundCustomEmoji
import ink.chyk.edelweiss.adapter.InboundMediaProcessor
import ink.chyk.edelweiss.adapter.InstantViewPage
import ink.chyk.edelweiss.adapter.MessageEditResult
import ink.chyk.edelweiss.adapter.OutgoingMediaType
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.PlatformApiException
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.markdown.TelegramText
import ink.chyk.edelweiss.adapter.markdown.renderTelegramHtml
import ink.chyk.edelweiss.adapter.markdown.renderTelegramMessage
import ink.chyk.edelweiss.adapter.redactPlatformApiResult
import ink.chyk.edelweiss.adapter.redactSecrets
import ink.chyk.edelweiss.adapter.rejectSensitivePlatformApiParams
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.integrations.jsbridge.JsRpcException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/** 可用 reaction 列表的缓存时间；平台侧设置很少变化，5 分钟足够避免重复查询又能自行恢复。 */
private const val AVAILABLE_REACTION_TTL_MS = 5 * 60 * 1000L

private val TELEGRAM_NATIVE_METHOD_NAME = Regex("^[A-Za-z][A-Za-z0-9]*$")

/** 不接收 chat_id 的 Bot API 方法；其余方法缺省 chat_id 时补当前聊天。 */
private val TELEGRAM_TARGETLESS_METHODS = setOf(
    "getMe",
    "getUpdates",
    "setWebhook",
    "deleteWebhook",
    "getWebhookInfo",
    "getFile",
    "getUserProfilePhotos",
    "getMyCommands",
    "setMyCommands",
    "deleteMyCommands",
    "getMyDefaultAdministratorRights",
    "setMyDefaultAdministratorRights",
    "getMyName",
    "setMyName",
    "getMyDescription",
    "setMyDescription",
    "getMyShortDescription",
    "setMyShortDescription",
    "getMyStarBalance",
    "getStarTransactions",
    "getAvailableGifts",
    "getBusinessConnection",
    "answerCallbackQuery",
    "answerInlineQuery",
    "answerWebAppQuery",
    "answerPreCheckoutQuery",
    "answerShippingQuery",
    "logOut",
    "close",
)

class TelegramClient(
    private val bridge: JsBridgeClient,
    private val allowedChats: Set<String>,
    private val accept: suspend (ChatEvent) -> Unit,
    private val onTyping: suspend (chatId: String, userId: String) -> Unit,
    private val blockedUsers: BlockedUserPolicy,
    private val mediaProcessor: InboundMediaProcessor? = null,
) : PlatformClient {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // 启停请求必须按调用顺序到达桥接端：同一次防抖里的 start / stop 乱序会让轮询停不下来。
    private val typingPollScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    @Volatile
    private var readyAtMs: Long? = null
    @Volatile
    private var job: Job? = null

    // chat 管理员很少调整可用 reaction，短 TTL 缓存既避免每次 react_message 都走 UserBot 查询，
    // 又能在设置变更后自行恢复。私聊不在 Edelweiss 的支持范围内，查询本身只对群/频道有效。
    private data class AvailableReactionCache(val emojis: List<String>, val expiresAtMs: Long)
    private val availableReactionCache = ConcurrentHashMap<String, AvailableReactionCache>()

    override val platform = "telegram"
    override val connectedAtMs: Long? get() = readyAtMs?.takeIf { bridge.connectedAtMs.value != null }

    override val isRunning: Boolean get() = job?.isActive == true

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                try {
                    runTelegram()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.error("Telegram event processing failed, restarting in 3 seconds", error)
                } finally {
                    withContext(NonCancellable) {
                        if (bridge.connectedAtMs.value != null) {
                            runCatching { withTimeout(3_000) { bridge.call(platform, "stop") } }
                                .onFailure { logger.warn("Failed to stop Telegram: {}", it.message) }
                        }
                    }
                }
                delay(3_000)
            }
        }
    }

    private suspend fun runTelegram(): Unit = coroutineScope {
        val stopped = Channel<Unit>(Channel.CONFLATED)
        launch(start = CoroutineStart.UNDISPATCHED) {
            bridge.listen(platform) { envelope, receivedAt ->
                if (envelope["name"]?.jsonPrimitive?.content == "stopped") stopped.trySend(Unit)
                else receive(envelope, receivedAt)
            }
        }
        bridge.connectedAtMs.collectLatest { connectedAt ->
            if (connectedAt == null) return@collectLatest
            while (isActive) {
                try {
                    bridge.call(platform, "start")
                    readyAtMs = Clock.System.now().toEpochMilliseconds()
                    logger.info("Telegram bridge connected")
                    stopped.receive()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.warn("Telegram startup failed: {}", error.message)
                } finally {
                    readyAtMs = null
                }
                delay(3_000)
            }
        }
    }

    @Synchronized
    override fun stop() {
        runBlocking { job?.cancelAndJoin() }
        job = null
        availableReactionCache.clear()
    }

    suspend fun getMe(): ChatUser = decode(call("getMe"))

    suspend fun sendMessage(chatId: String, message: OutgoingMessage): TelegramMessage {
        if (message.attachments.isEmpty()) {
            // sendRichMessage 没有 link_preview_options，要求禁用预览的通知走普通 HTML。
            val text = if (message.disableLinkPreview) {
                TelegramText.Standard(renderTelegramHtml(message.text))
            } else {
                renderTelegramMessage(message.text)
            }
            return when (text) {
                is TelegramText.Standard -> sendMessage(
                    chatId, text.html, message.replyToMessageId, html = true,
                    disableLinkPreview = message.disableLinkPreview,
                )
                is TelegramText.Rich -> decode(call("sendRichMessage", buildJsonObject {
                    put("chatId", rawChatId(chatId))
                    put("text", text.html)
                    message.replyToMessageId?.let { put("replyToMessageId", it) }
                }))
            }
        }
        val renderedCaption = message.text
            .takeIf { it.isNotEmpty() }
            ?.let { renderTelegramHtml(it, foldLongMessage = false) }
        var first: TelegramMessage? = null
        for ((index, attachment) in message.attachments.withIndex()) {
            val type = when (attachment.type) {
                OutgoingMediaType.IMAGE -> "photo"
                OutgoingMediaType.VIDEO -> "video"
                OutgoingMediaType.VOICE -> "voice"
                OutgoingMediaType.FILE -> "document"
                OutgoingMediaType.AUDIO -> "audio"
                OutgoingMediaType.ANIMATION -> "animation"
                OutgoingMediaType.VIDEO_NOTE -> "video_note"
            }
            val caption = renderedCaption.takeIf { index == 0 }
            val sent = sendMedia(
                chatId = chatId,
                mediaType = type,
                source = attachment.source,
                fileName = attachment.fileName,
                caption = caption,
                replyToMessageId = message.replyToMessageId,
                html = caption != null,
            )
            if (first == null) first = sent
        }
        return requireNotNull(first)
    }

    suspend fun sendMessage(
        chatId: String,
        text: String,
        replyToMessageId: String? = null,
        html: Boolean = false,
        disableLinkPreview: Boolean = false,
    ): TelegramMessage = decode(call("sendMessage", buildJsonObject {
        if (disableLinkPreview) put("disableLinkPreview", true)
        put("chatId", rawChatId(chatId))
        put("text", text)
        put("html", html)
        replyToMessageId?.let { put("replyToMessageId", it) }
    }))

    suspend fun editMessage(chatId: String, messageId: String, text: String): MessageEditResult {
        val rendered = renderTelegramMessage(text)
        return decode(call("editMessage", buildJsonObject {
            put("chatId", rawChatId(chatId))
            put("messageId", messageId)
            put("text", rendered.html)
            put("rich", rendered is TelegramText.Rich)
            put("caption", renderTelegramHtml(text, foldLongMessage = false))
        }))
    }

    suspend fun sendMedia(
        chatId: String,
        mediaType: String,
        source: AttachmentSource,
        fileName: String? = null,
        caption: String? = null,
        replyToMessageId: String? = null,
        html: Boolean = false,
    ): TelegramMessage {
        val params = buildJsonObject {
            put("chatId", rawChatId(chatId))
            put("mediaType", mediaType)
            fileName?.let { put("fileName", it) }
            caption?.let { put("caption", it) }
            if (html) put("html", true)
            replyToMessageId?.let { put("replyToMessageId", it) }
        }
        return decode(runningBridge().upload("media", params, source::openStream))
    }

    suspend fun sendReaction(chatId: String, messageId: String, emoji: String) {
        call("sendReaction", buildJsonObject {
            put("chatId", rawChatId(chatId))
            put("messageId", messageId)
            put("emoji", emoji)
        })
    }

    suspend fun getAvailableReactions(chatId: String): List<String> {
        val now = Clock.System.now().toEpochMilliseconds()
        availableReactionCache[chatId]?.takeIf { it.expiresAtMs > now }?.let { return it.emojis }

        val result = call("getAvailableReactions", buildJsonObject { put("chatId", rawChatId(chatId)) })
        val emojis = result.jsonObject.getValue("emojis").jsonArray.map { it.jsonPrimitive.content }
        availableReactionCache[chatId] = AvailableReactionCache(emojis, now + AVAILABLE_REACTION_TTL_MS)
        return emojis
    }

    suspend fun sendTyping(chatId: String) {
        call("sendTyping", buildJsonObject { put("chatId", rawChatId(chatId)) })
    }

    /** 开关某个 chat 的主动 typing 轮询；桥接端负责轮询本身和在线心跳，失败只记录。 */
    fun setTypingPoll(chatId: String, enabled: Boolean) {
        typingPollScope.launch {
            try {
                call(
                    if (enabled) "startTypingPoll" else "stopTypingPoll",
                    buildJsonObject { put("chatId", rawChatId(chatId)) },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Telegram typing poll request failed: chatId={} enabled={}", chatId, enabled, error)
            }
        }
    }

    suspend fun getChatTitle(chatId: String): String =
        call("getChat", buildJsonObject { put("chatId", rawChatId(chatId)) })
            .jsonObject.getValue("title").jsonPrimitive.content

    suspend fun getHistory(chatId: String, limit: Int = 50, beforeMessageId: String? = null): List<ChatEvent> {
        require(limit in 1..100)
        val messages: List<TelegramMessage> = decode(call("getHistory", buildJsonObject {
            put("chatId", rawChatId(chatId))
            put("limit", limit)
            beforeMessageId?.let { put("beforeMessageId", it) }
        }))
        val receivedAt = Clock.System.now()
        return messages.sortedBy { it.messageId.toLong() }
            .map { TelegramEventMapper.message(it, receivedAt) }
            .mapNotNull(blockedUsers::redact)
    }

    suspend fun getMessages(chatId: String, messageIds: List<String>): List<ChatEvent> {
        require(messageIds.size <= 100)
        val messages: List<TelegramMessage> = decode(call("getMessages", buildJsonObject {
            put("chatId", rawChatId(chatId))
            putJsonArray("messageIds") { messageIds.forEach { add(it) } }
        }))
        val receivedAt = Clock.System.now()
        return messages.map { TelegramEventMapper.message(it, receivedAt) }
            .mapNotNull(blockedUsers::redact)
    }

    suspend fun downloadMedia(ref: JsonObject): ByteArray {
        val result = call("downloadMedia", buildJsonObject {
            put("chatId", ref.getValue("chatId"))
            put("messageId", ref.getValue("messageId"))
            ref["mediaKey"]?.let { put("mediaKey", it) }
        })
        return Base64.getDecoder().decode(result.jsonObject.getValue("base64").jsonPrimitive.content)
    }

    suspend fun getCustomEmojiStickers(customEmojiIds: List<String>): List<TelegramCustomEmojiSticker> {
        require(customEmojiIds.size in 1..200) { "Expected 1..200 customEmojiIds" }
        return decode(call("getCustomEmojiStickers", buildJsonObject {
            putJsonArray("customEmojiIds") { customEmojiIds.forEach { add(it) } }
        }))
    }

    suspend fun downloadFile(fileId: String): ByteArray {
        val result = call("downloadFile", buildJsonObject { put("fileId", fileId) })
        return Base64.getDecoder().decode(result.jsonObject.getValue("base64").jsonPrimitive.content)
    }

    suspend fun fetchInstantView(url: String): InstantViewPage? {
        val result = call("getInstantView", buildJsonObject { put("url", url) })
        if (result is JsonNull) return null
        return decode(result)
    }

    suspend fun downloadInstantViewPhoto(pageUrl: String, photoId: String): ByteArray {
        val result = call("downloadInstantViewPhoto", buildJsonObject {
            put("url", pageUrl)
            put("photoId", photoId)
        })
        return Base64.getDecoder().decode(result.jsonObject.getValue("base64").jsonPrimitive.content)
    }

    //region 原生 API

    /**
     * 调用当前聊天的 Telegram Bot API。
     *
     * 预处理在这里集中完成：方法名校验、凭证类参数拒绝、当前 chat_id 的补全与跨聊天拒绝。
     * 平台密钥只用于输出脱敏，不进入请求。
     */
    suspend fun callPlatformApi(chatId: String, method: String, params: JsonObject): JsonElement {
        if (!TELEGRAM_NATIVE_METHOD_NAME.matches(method)) {
            throw PlatformApiException("Invalid Telegram Bot API method name: \"$method\"")
        }
        rejectSensitivePlatformApiParams(params)
        val target = rawChatId(chatId)
        val targeted = withTelegramTarget(method, target, params)
        return try {
            val result = call("callBotApi", buildJsonObject {
                put("method", method)
                put("params", targeted)
            })
            redactPlatformApiResult(result, listOf(bridge.key))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw PlatformApiException(
                redactSecrets(error.message ?: "Telegram Bot API call failed", listOf(bridge.key)),
            )
        }
    }

    private fun withTelegramTarget(method: String, rawChatId: String, params: JsonObject): JsonObject {
        val existing = params["chat_id"]
        val normalized = existing?.let(::normalizeTelegramChatId)
        if (normalized != null && normalized != rawChatId) {
            throw PlatformApiException(
                "chat_id refers to another chat; call_platform_api only operates on the current chat",
            )
        }
        if (existing != null) {
            return JsonObject(params + ("chat_id" to JsonPrimitive(rawChatId)))
        }
        if (method in TELEGRAM_TARGETLESS_METHODS) return params
        return JsonObject(params + ("chat_id" to JsonPrimitive(rawChatId)))
    }

    private fun normalizeTelegramChatId(value: JsonElement): String {
        val primitive = value as? JsonPrimitive
            ?: throw PlatformApiException("Invalid Telegram chat_id")
        val raw = primitive.content.removePrefix("telegram:")
        if (!Regex("-?\\d+").matches(raw)) {
            throw PlatformApiException("Invalid Telegram chat_id: \"${primitive.content}\"")
        }
        return raw
    }

    //endregion

    private fun rawChatId(chatId: String): String {
        require(Regex("""telegram:-?\d+""").matches(chatId)) { "Expected a telegram: chat ID" }
        return chatId.removePrefix("telegram:")
    }

    private suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement =
        runningBridge().call(platform, method, params)

    private fun runningBridge(): JsBridgeClient {
        if (!isRunning) throw JsRpcException("DISCONNECTED", "Telegram adapter is not running")
        return bridge
    }

    private inline fun <reified Value> decode(value: JsonElement): Value =
        json.decodeFromJsonElement(value)

    private suspend fun receive(envelope: JsonObject, receivedAt: Instant) {
        val name = envelope.getValue("name").jsonPrimitive.content
        val data = envelope.getValue("data")
        if (name == "delete") {
            val deleted = json.decodeFromJsonElement<Deleted>(data)
            for (messageId in deleted.messageIds) {
                processEvent(ChatEvent(
                    "telegram:${deleted.chatId}", receivedAt, Instant.fromEpochMilliseconds(deleted.dateMs),
                    ChatEventPayload.Delete(messageId),
                ))
            }
            return
        }
        val event = when (name) {
            "message", "edit" -> TelegramEventMapper.message(
                json.decodeFromJsonElement<TelegramMessage>(data), receivedAt, name == "edit",
            )
            "reaction" -> {
                val reaction = json.decodeFromJsonElement<Reaction>(data)
                ChatEvent(
                    "telegram:${reaction.chatId}", receivedAt, Instant.fromEpochMilliseconds(reaction.dateMs),
                    ChatEventPayload.Reaction(reaction.messageId, reaction.emoji, reaction.count, reaction.sender),
                )
            }
            "typing" -> {
                val typing = json.decodeFromJsonElement<TelegramTyping>(data)
                val chatId = "telegram:${typing.chatId}"
                if (chatId in allowedChats) onTyping(chatId, typing.userId)
                return
            }
            else -> return
        }
        processEvent(event)
    }

    private suspend fun processEvent(event: ChatEvent) {
        if (event.chatId !in allowedChats) return
        val accepted = blockedUsers.redact(event)
        if (accepted == null) {
            logger.debug(
                "Dropped event from blocked user: chatId={} type={}",
                event.chatId, event.payload::class.simpleName,
            )
            return
        }
        if (accepted !== event) {
            logger.debug(
                "Redacted message from blocked user: chatId={} messageId={}",
                event.chatId, (event.payload as? ChatEventPayload.Message)?.messageId,
            )
        }
        val enriched = mediaProcessor?.process(
            event = accepted,
            archive = ::archivesInboundMedia,
            download = { attachment ->
                val ref = requireNotNull(attachment.fileRef) { "Missing Telegram file reference" }
                downloadMedia(ref)
            },
            resolveCustomEmojis = { emojiFallbacks ->
                resolveCustomEmojiSources(emojiFallbacks)
            },
        ) ?: accepted
        accept(enriched)
    }

    /**
     * 归档图片系，不超过 [INBOUND_ARCHIVE_SIZE_LIMIT]。
     *
     * 视频、语音和附件不归档：它们在 Telegram 服务端持久保存，事后按 `chatId + messageId` 回取即可，
     * 入站不再下载一遍。更大的图片同样留到模型要的时候按需取。
     */
    private fun archivesInboundMedia(attachment: ChatAttachment): Boolean {
        val size = (attachment.fileRef?.get("fileSize") as? JsonPrimitive)?.content?.toLongOrNull()
        return attachment.type in ARCHIVED_ATTACHMENT_TYPES && (size == null || size <= INBOUND_ARCHIVE_SIZE_LIMIT)
    }

    private suspend fun resolveCustomEmojiSources(
        emojiFallbacks: Map<String, String>,
    ): Map<String, InboundCustomEmoji> {
        if (emojiFallbacks.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, InboundCustomEmoji>(emojiFallbacks.size)
        for (chunk in emojiFallbacks.keys.chunked(200)) {
            val stickers = getCustomEmojiStickers(chunk)
            for (sticker in stickers) {
                val id = sticker.customEmojiId.takeIf { it.isNotBlank() } ?: continue
                result[id] = InboundCustomEmoji(
                    customEmojiId = id,
                    fallbackEmoji = emojiFallbacks[id].orEmpty().ifBlank { sticker.emoji.orEmpty() },
                    isAnimated = sticker.isAnimated,
                    isVideo = sticker.isVideo,
                    stickerSetName = sticker.setTitle ?: sticker.setName,
                    download = { downloadFile(sticker.fileId) },
                )
            }
        }
        return result
    }

    private companion object {
        val ARCHIVED_ATTACHMENT_TYPES = setOf(
            ChatAttachmentType.PHOTO,
            ChatAttachmentType.STICKER,
            ChatAttachmentType.ANIMATION,
        )
    }

    @Serializable
    private data class Deleted(val chatId: String, val messageIds: List<String>, val dateMs: Long)

    @Serializable
    private data class Reaction(
        val chatId: String,
        val messageId: String,
        val dateMs: Long,
        val emoji: String,
        val count: Int,
        val sender: ChatUser? = null,
    )
}
