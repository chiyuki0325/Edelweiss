package ink.chyk.edelweiss.adapter.qqbot

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.INBOUND_ARCHIVE_SIZE_LIMIT
import ink.chyk.edelweiss.adapter.InboundMediaProcessor
import ink.chyk.edelweiss.adapter.OutgoingMediaType
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.downloadUrl
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.config.QQBotConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.websocket.WebSockets
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * QQ 官方 Bot 的平台连接与收发。
 *
 * 同一个 Client 服务配置中所有 QQ 单聊和群聊：共享 token、WebSocket 网关和 HTTP 客户端，
 * 每个 chat 有独立的事件队列，按接收顺序转换并交给会话。事件只保存在内存队列里，
 * 进程重启后不补发；网关重连时通过 session_id + s 恢复，重复推送的 message_id 在入口去重。
 */
class QQBotClient(
    private val config: QQBotConfig,
    private val allowedChats: Set<String>,
    private val accept: suspend (ChatEvent) -> Unit,
    private val blockedUsers: BlockedUserPolicy,
    private val mediaProcessor: InboundMediaProcessor? = null,
) : PlatformClient {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selfMutex = Mutex()

    @Volatile private var job: Job? = null
    @Volatile private var api: QQBotApi? = null
    @Volatile private var gateway: QQBotGateway? = null
    @Volatile private var queues: Map<String, Channel<ChatEvent>>? = null
    @Volatile private var selfUser: ChatUser? = null

    private val titleCache = ConcurrentHashMap<String, TitleCache>()
    private val anchors = ConcurrentHashMap<Pair<String, String>, ReplyAnchor>()
    private val latestMessageId = ConcurrentHashMap<String, String>()
    private val seenMessages = LinkedHashMap<String, LinkedHashSet<String>>()

    override val platform = "qqbot"
    override val isConnected: Boolean get() = gateway?.isConnected == true
    override val isRunning: Boolean get() = job?.isActive == true

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        val http = HttpClient(Java) {
            install(WebSockets) {
                maxFrameSize = Long.MAX_VALUE
            }
        }
        val api = QQBotApi(config, http)
        val channels = allowedChats.associateWith { Channel<ChatEvent>(EVENT_QUEUE_CAPACITY) }
        this.api = api
        this.queues = channels
        job = scope.launch {
            try {
                selfUser = try {
                    api.getMe()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.warn(
                        "QQ Bot self lookup failed before connecting: {}",
                        error.message ?: error::class.simpleName,
                    )
                    null
                }
                coroutineScope {
                    channels.forEach { (chatId, channel) ->
                        launch { consume(chatId, channel) }
                    }
                    val gateway = QQBotGateway(
                        api = api,
                        http = http,
                        onDispatch = { eventType, data ->
                            val event = QQBotEventMapper.map(eventType, data, Clock.System.now(), selfUser)
                            if (event != null) enqueue(event)
                        },
                        onReady = { selfUser = it },
                    )
                    this@QQBotClient.gateway = gateway
                    gateway.run()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.error("QQ Bot adapter stopped", error)
            } finally {
                channels.values.forEach { it.close() }
                this@QQBotClient.gateway = null
                this@QQBotClient.queues = null
                this@QQBotClient.api = null
                http.close()
            }
        }
    }

    @Synchronized
    override fun stop() {
        runBlocking { job?.cancelAndJoin() }
        job = null
        queues = null
        api = null
        selfUser = null
        anchors.clear()
        latestMessageId.clear()
        synchronized(seenMessages) { seenMessages.clear() }
        titleCache.clear()
    }

    suspend fun getMe(): ChatUser {
        selfUser?.let { return it }
        return selfMutex.withLock {
            selfUser ?: currentApi().getMe().also { selfUser = it }
        }
    }

    suspend fun getChatTitle(chatId: String): String {
        val now = System.currentTimeMillis()
        titleCache[chatId]?.takeIf { now - it.fetchedAtMs < TITLE_TTL_MS }?.let { return it.title }
        val target = chatId.substringAfterLast(':')
        val title = try {
            when {
                chatId.startsWith("qqbot:group:") -> currentApi().getGroupName(target)
                chatId.startsWith("qqbot:c2c:") -> currentApi().getUserName(target)
                else -> null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.debug("QQ Bot title lookup failed: chatId={} error={}", chatId, error.message)
            null
        }
        val resolved = title?.takeIf { it.isNotBlank() } ?: chatId
        titleCache[chatId] = TitleCache(resolved, now)
        return resolved
    }

    suspend fun sendMessage(chatId: String, message: OutgoingMessage): String {
        require(chatId in allowedChats) { "QQ Bot chat is not configured: $chatId" }
        val api = currentApi()
        val anchor = resolveAnchor(chatId, message.replyToMessageId)
        var firstId: String? = null

        if (message.text.isNotBlank()) {
            for (chunk in chunkQQBotMarkdown(message.text)) {
                if (chunk.isBlank()) continue
                val response = sendBody(chatId, buildJsonObject {
                    put("msg_type", 2)
                    put("markdown", buildJsonObject { put("content", chunk) })
                }, anchor)
                if (firstId == null) firstId = response.id
            }
        }

        for (attachment in message.attachments) {
            val bytes = withContext(Dispatchers.IO) {
                attachment.source.openStream().use { it.readBytes() }
            }
            val upload = api.uploadMedia(chatId, fileType(attachment.type), attachment.fileName, bytes)
            val response = sendBody(chatId, buildJsonObject {
                put("msg_type", 7)
                put("media", buildJsonObject { put("file_info", upload.fileInfo) })
            }, anchor)
            if (firstId == null) firstId = response.id
        }

        return firstId ?: error("QQ Bot message contained no text or attachments")
    }

    suspend fun downloadMedia(attachment: ChatAttachment): ByteArray {
        val ref = requireNotNull(attachment.fileRef) { "QQ Bot attachment has no file reference" }
        val urls = buildList {
            if (attachment.type == ChatAttachmentType.VOICE) {
                ref.text("voiceWavUrl")?.takeIf { it.isNotBlank() }?.let(::add)
            }
            ref.text("url")?.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
        require(urls.isNotEmpty()) { "QQ Bot attachment has no download URL" }

        var lastError: Exception? = null
        for (url in urls) {
            try {
                return downloadUrl(url)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("QQ Bot attachment download failed")
    }

    private fun enqueue(event: ChatEvent) {
        val queue = queues?.get(event.chatId) ?: return
        val message = event.payload as? ChatEventPayload.Message
        if (message != null) {
            if (!remember(event.chatId, message.messageId)) return
            if (!message.isMyself && !message.isSelfSent) {
                anchors[event.chatId to message.messageId] = ReplyAnchor(
                    message.messageId,
                    event.receivedAt.toEpochMilliseconds(),
                    replyLimit(event.chatId),
                )
                latestMessageId[event.chatId] = message.messageId
                pruneAnchors()
            }
        }
        if (!queue.trySend(event).isSuccess) {
            logger.error(
                "QQ Bot event queue is full: chatId={} messageId={}",
                event.chatId, message?.messageId,
            )
        }
    }

    private suspend fun consume(chatId: String, channel: Channel<ChatEvent>) {
        try {
            for (event in channel) {
                try {
                    val redacted = blockedUsers.redact(event) ?: continue
                    val processed = mediaProcessor?.process(
                        event = redacted,
                        archive = ::archivesInboundMedia,
                        download = { attachment ->
                            withTimeoutOrNull(INBOUND_ARCHIVE_TIMEOUT_MS) { downloadMedia(attachment) }
                                ?: error("QQ Bot inbound archiving timed out")
                        },
                    ) ?: redacted
                    accept(processed)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.error(
                        "QQ Bot event processing failed: chatId={} messageId={} error={}",
                        chatId,
                        (event.payload as? ChatEventPayload.Message)?.messageId,
                        error.message ?: error::class.simpleName,
                    )
                }
            }
        } finally {
            channel.close()
        }
    }

    private fun archivesInboundMedia(attachment: ChatAttachment): Boolean {
        val size = attachment.fileRef?.text("fileSize")?.toLongOrNull()
        return size == null || size <= INBOUND_ARCHIVE_SIZE_LIMIT
    }

    private suspend fun sendBody(chatId: String, body: JsonObject, anchor: ReplyAnchor?): QQBotMessageResponse {
        val seq = anchor?.acquire(System.currentTimeMillis())
        val request = if (anchor != null && seq != null) {
            buildJsonObject {
                body.forEach { (key, value) -> put(key, value) }
                put("msg_id", anchor.messageId)
                put("msg_seq", seq)
            }
        } else {
            body
        }
        return try {
            currentApi().sendMessage(chatId, request)
        } catch (error: QQBotApiException) {
            val code = error.code
            if (anchor != null && seq != null && code != null && code in PASSIVE_REPLY_ERROR_CODES) {
                logger.info("QQ Bot passive reply rejected (code={}); retrying as proactive", code)
                currentApi().sendMessage(chatId, body)
            } else {
                throw error
            }
        }
    }

    private fun resolveAnchor(chatId: String, explicitMessageId: String?): ReplyAnchor? {
        explicitMessageId?.let { anchors[chatId to it] }?.let { return it }
        return latestMessageId[chatId]?.let { anchors[chatId to it] }
    }

    private fun remember(chatId: String, messageId: String): Boolean = synchronized(seenMessages) {
        val ids = seenMessages.getOrPut(chatId) { LinkedHashSet() }
        if (!ids.add(messageId)) {
            false
        } else {
            if (ids.size > MAX_SEEN_MESSAGES) ids.remove(ids.first())
            true
        }
    }

    private fun pruneAnchors() {
        if (anchors.size <= MAX_ANCHORS) return
        val cutoff = System.currentTimeMillis() - PASSIVE_REPLY_TTL_MS
        anchors.entries.removeIf { it.value.receivedAtMs < cutoff }
        if (anchors.size <= MAX_ANCHORS) return
        val iterator = anchors.entries.iterator()
        var remaining = anchors.size - MAX_ANCHORS
        while (iterator.hasNext() && remaining > 0) {
            iterator.next()
            iterator.remove()
            remaining--
        }
    }

    private fun currentApi(): QQBotApi = requireNotNull(api) { "QQ Bot adapter is not running" }

    private fun fileType(type: OutgoingMediaType): Int = when (type) {
        OutgoingMediaType.IMAGE, OutgoingMediaType.ANIMATION -> 1
        OutgoingMediaType.VIDEO, OutgoingMediaType.VIDEO_NOTE -> 2
        OutgoingMediaType.VOICE -> 3
        OutgoingMediaType.AUDIO, OutgoingMediaType.FILE -> 4
    }

    private fun replyLimit(chatId: String): Int =
        if (chatId.startsWith("qqbot:group:")) GROUP_PASSIVE_REPLY_LIMIT else C2C_PASSIVE_REPLY_LIMIT

    private data class TitleCache(val title: String, val fetchedAtMs: Long)

    /**
     * 一条入站消息对应的被动回复额度。
     *
     * 平台按 msg_id 限制回复次数：单聊 4 次，群聊 5 次，有效期 60 分钟。
     * 这里在本地先扣减，额度用完后发送方自动改用主动消息。
     */
    private class ReplyAnchor(
        val messageId: String,
        val receivedAtMs: Long,
        private val limit: Int,
    ) {
        private var replies = 0

        @Synchronized
        fun acquire(nowMs: Long): Int? {
            if (nowMs - receivedAtMs > PASSIVE_REPLY_TTL_MS) return null
            if (replies >= limit) return null
            replies++
            return replies
        }
    }

    private companion object {
        const val EVENT_QUEUE_CAPACITY = 256
        const val INBOUND_ARCHIVE_TIMEOUT_MS = 5 * 60 * 1000L
        const val TITLE_TTL_MS = 10 * 60 * 1000L
        const val PASSIVE_REPLY_TTL_MS = 60 * 60 * 1000L
        const val MAX_SEEN_MESSAGES = 10_000
        const val MAX_ANCHORS = 10_000
        const val C2C_PASSIVE_REPLY_LIMIT = 4
        const val GROUP_PASSIVE_REPLY_LIMIT = 5
        val PASSIVE_REPLY_ERROR_CODES = setOf(304103, 40034005, 40034024, 40034128)
    }
}
