package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.AttachmentSource
import ink.chyk.edelweiss.adapter.InboundMediaEnricher
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.OutgoingMediaType
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.markdown.PlainTextSegment
import ink.chyk.edelweiss.adapter.markdown.renderPlainTextSegments
import ink.chyk.edelweiss.adapter.models.*
import ink.chyk.edelweiss.config.OneBotConfig
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.time.Clock

class OneBotClient(
    private val config: OneBotConfig,
    private val allowedChats: Set<String>,
    private val inbox: OneBotInboxRepository,
    private val mediaEnricher: InboundMediaEnricher? = null,
) : PlatformClient {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val mutableEvents = MutableSharedFlow<StoredChatEvent>(extraBufferCapacity = 64)
    override val events = mutableEvents.asSharedFlow()
    private var ingress: OneBotIngress? = null
    private var job: Job? = null
    @Volatile private var client: OneBotTransport? = null
    private var contacts: OneBotContacts? = null
    val isConnected: Boolean get() = client?.isConnected == true

    override val isRunning: Boolean get() = job?.isActive == true

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        val incoming = OneBotIngress(
            allowedChats, inbox,
            transform = { raw, receivedAt ->
                val mapped = OneBotEventMapper.map(hydrateMessage(raw), receivedAt)
                mapped?.let { event ->
                    mediaEnricher?.enrich(event) { attachment ->
                        downloadMedia(event.chatId, attachment)
                    } ?: event
                }
            },
            publish = { mutableEvents.emit(it) },
        )
        val transport = OneBotTransport(config) { raw, receivedAt ->
            incoming.enqueue(raw, receivedAt)
        }
        ingress = incoming
        client = transport
        contacts = OneBotContacts(transport::call)
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                incoming.run()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                logger.error("OneBot adapter stopped because an incoming event could not be processed")
            } finally {
                transport.close()
            }
        }
        try {
            transport.start()
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    @Synchronized
    override fun stop() {
        runBlocking { job?.cancelAndJoin() }
        job = null
        ingress = null
        client = null
        contacts = null
    }

    suspend fun getMe(): ChatUser {
        val data = call("get_login_info").jsonObject
        return OneBotEventMapper.user(data, data.requiredText("user_id"), data.requiredText("user_id"))
    }

    suspend fun getChatTitle(chatId: String): String {
        val target = target(chatId)
        val privateChat = chatId.startsWith("onebot:private:")
        val data = call(if (privateChat) "get_stranger_info" else "get_group_info", target).jsonObject
        return (if (privateChat) data.text("remark")?.takeIf { it.isNotBlank() } ?: data.text("nickname")
        else data.text("group_name"))?.takeIf { it.isNotBlank() } ?: chatId
    }

    suspend fun getGroupMember(chatId: String, userId: String): ChatUser {
        require(!chatId.startsWith("onebot:private:")) { "Group chat required" }
        target(chatId)
        val user = requireNotNull(contacts) { "OneBot adapter is not running" }
            .getGroupMember(chatId.removePrefix("onebot:"), userId)
        return user.copy(isBot = user.id == client?.selfId)
    }

    suspend fun sendMessage(chatId: String, message: OutgoingMessage): String {
        val segments = buildList {
            if (message.text.isNotEmpty()) {
                for (part in renderPlainTextSegments(message.text)) {
                    when (part) {
                        is PlainTextSegment.Text -> appendTextSegment(part.text)
                        is PlainTextSegment.CodeBlock -> appendCodeBlockSegment(part)
                    }
                }
            }
            for (attachment in message.attachments) {
                val type = when (attachment.type) {
                    OutgoingMediaType.IMAGE, OutgoingMediaType.ANIMATION -> "image"
                    OutgoingMediaType.VIDEO, OutgoingMediaType.VIDEO_NOTE -> "video"
                    OutgoingMediaType.VOICE, OutgoingMediaType.AUDIO -> "record"
                    OutgoingMediaType.FILE -> "file"
                }
                val file = encodeMedia(attachment.source)
                add(OneBotSegment(type, buildJsonObject {
                    put("file", file)
                    attachment.fileName?.let { put("name", it) }
                }))
            }
        }
        return sendSegments(chatId, segments, message.replyToMessageId)
    }

    private fun MutableList<OneBotSegment>.appendTextSegment(text: String) {
        if (text.isEmpty()) return
        val previous = lastOrNull()
        if (previous?.type == "text") {
            val merged = "${previous.data.text("text").orEmpty()}\n$text"
            set(lastIndex, oneBotSegment("text", "text" to merged))
        } else {
            add(oneBotSegment("text", "text" to text))
        }
    }

    private suspend fun MutableList<OneBotSegment>.appendCodeBlockSegment(block: PlainTextSegment.CodeBlock) {
        if (block.code.isBlank()) {
            appendTextSegment(block.toMarkdownFence())
            return
        }
        try {
            val png = renderCodeBlockWithSilicon(block.code, block.language)
            if (png != null) {
                add(oneBotSegment("image", "file" to "base64://${Base64.getEncoder().encodeToString(png)}"))
            } else {
                appendTextSegment(block.toMarkdownFence())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("Failed to render OneBot code block with silicon; falling back to plain text", error)
            appendTextSegment(block.toMarkdownFence())
        }
    }

    suspend fun sendMessage(chatId: String, text: String, replyToMessageId: String? = null): String =
        sendSegments(chatId, listOf(oneBotSegment("text", "text" to text)), replyToMessageId)

    suspend fun sendSegments(
        chatId: String,
        segments: List<OneBotSegment>,
        replyToMessageId: String? = null,
    ): String {
        val target = target(chatId)
        val transport = client ?: error("OneBot adapter is not running")
        val selfId = transport.selfId ?: error("OneBot is disconnected")
        val messages = replyToMessageId?.let { listOf(oneBotSegment("reply", "id" to it)) }.orEmpty() + segments
        val result = transport.call("send_msg", buildJsonObject {
            target.forEach { (key, value) -> put(key, value) }
            put("message_type", if (chatId.startsWith("onebot:private:")) "private" else "group")
            put("message", oneBotJson.encodeToJsonElement(messages))
        }).jsonObject
        val messageId = result.requiredText("message_id")
        val now = Clock.System.now()
        val raw = buildJsonObject {
            put("post_type", "message_sent")
            put("self_id", selfId)
            put("user_id", selfId)
            put("target_id", chatId.substringAfterLast(':'))
            put("message_id", messageId)
            put("message_type", if (chatId.startsWith("onebot:private:")) "private" else "group")
            if (!chatId.startsWith("onebot:private:")) put("group_id", chatId.removePrefix("onebot:"))
            put("time", now.epochSeconds)
            put("message", oneBotJson.encodeToJsonElement(messages))
        }
        ingress?.submit(raw, now) ?: error("OneBot stopped after sending; message was sent")
        return messageId
    }

    suspend fun sendMedia(
        chatId: String,
        mediaType: String,
        source: AttachmentSource,
        fileName: String? = null,
        caption: String? = null,
        replyToMessageId: String? = null,
    ): String {
        require(mediaType in setOf("image", "record", "video", "file")) { "Unsupported OneBot media type" }
        val file = encodeMedia(source)
        val media = OneBotSegment(mediaType, buildJsonObject {
            put("file", file)
            fileName?.let { put("name", it) }
        })
        return sendSegments(
            chatId,
            listOf(media) + caption?.let { listOf(oneBotSegment("text", "text" to it)) }.orEmpty(),
            replyToMessageId,
        )
    }

    suspend fun getHistory(chatId: String, limit: Int = 20, beforeMessageId: String? = null): List<ChatEvent> {
        require(!chatId.startsWith("onebot:private:")) { "OneBot private history is not supported" }
        require(limit in 1..100)
        val params = buildJsonObject {
            target(chatId).forEach { (key, value) -> put(key, value) }
            put("count", limit)
            beforeMessageId?.let { put("message_seq", it.toLong()) }
        }
        val messages = call("get_group_msg_history", params).jsonObject.getValue("messages").jsonArray
        val now = Clock.System.now()
        return messages.mapNotNull { entry ->
            val raw = JsonObject(entry.jsonObject + buildJsonObject {
                put("post_type", "message")
                put("message_type", "group")
                put("group_id", chatId.removePrefix("onebot:"))
                client?.selfId?.let { put("self_id", it) }
            })
            OneBotEventMapper.map(hydrateMessage(raw, replay = true), now)
        }.sortedBy { it.occurredAt }.takeLast(limit)
    }

    suspend fun downloadMedia(chatId: String, attachment: ChatAttachment): ByteArray {
        target(chatId)
        val file = requireNotNull(attachment.fileRef) { "Missing OneBot file reference" }
        if (file.startsWith("base64://")) return decodeMedia(file.removePrefix("base64://"))
        val action = when (attachment.type) {
            ChatAttachmentType.PHOTO, ChatAttachmentType.STICKER, ChatAttachmentType.ANIMATION -> "get_image"
            ChatAttachmentType.VOICE -> "get_record"
            else -> "get_file"
        }
        val data = call(action, buildJsonObject {
            put("file", file)
            if (action == "get_record") put("out_format", "mp3")
        }).jsonObject
        data.text("base64")?.let { return decodeMedia(it.removePrefix("base64://")) }
        data.text("file")?.takeIf { it.startsWith("base64://") }?.let {
            return decodeMedia(it.removePrefix("base64://"))
        }
        val url = data.text("url") ?: data.text("file")?.takeIf { it.startsWith("http") }
            ?: error("OneBot returned only a remote local path; configure a downloadable URL or base64 response")
        require(url.startsWith("http://") || url.startsWith("https://")) { "Invalid OneBot download URL" }
        // 媒体URL可能携带访问凭据，下载失败只向调用者返回状态，避免原始HTTP异常带出URL。
        try {
            return HttpClient(Java) {
                install(HttpTimeout) { requestTimeoutMillis = 60_000 }
            }.use { http ->
                http.prepareGet(url).execute { response ->
                    if (!response.status.isSuccess()) throw OneBotApiException(
                        action, response.status.value, "OneBot media download failed (HTTP ${response.status.value})",
                    )
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    val channel = response.bodyAsChannel()
                    while (true) {
                        val count = channel.readAvailable(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: OneBotApiException) {
            throw error
        } catch (_: Exception) {
            throw OneBotApiException(action, null, "OneBot media download failed")
        }
    }

    private suspend fun encodeMedia(source: AttachmentSource): String = withContext(Dispatchers.IO) {
        val output = ByteArrayOutputStream()
        source.openStream().use { input ->
            Base64.getEncoder().wrap(output).use { encoded -> input.copyTo(encoded) }
        }
        "base64://${output.toString(Charsets.US_ASCII)}"
    }

    private fun decodeMedia(value: String): ByteArray = Base64.getDecoder().decode(value)

    private suspend fun hydrateMessage(raw: JsonObject, replay: Boolean = false): JsonObject {
        if (raw.text("post_type") !in setOf("message", "message_sent")) return raw
        val sender = raw["sender"] as? JsonObject ?: JsonObject(emptyMap())
        val senderId = raw.text("user_id") ?: sender.text("user_id")
        val source = raw["raw"] as? JsonObject
        val remark = if (senderId == null || senderId == raw.text("self_id")) null else try {
            contacts?.getFriendRemark(senderId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        // 好友备注是本账号对人的称呼，优先于群名片；NapCat原始字段可补全标准sender缺失的名字。
        val resolvedSender = buildJsonObject {
            sender.forEach { (key, value) -> put(key, value) }
            fun firstName(vararg names: String?): String? = names.firstOrNull { !it.isNullOrBlank() }
            firstName(remark, source?.text("sendRemarkName"), sender.text("remark"))?.let { put("remark", it) }
            firstName(source?.text("sendMemberName"), sender.text("card"))?.let { put("card", it) }
            firstName(source?.text("sendNickName"), sender.text("nickname"))?.let { put("nickname", it) }
        }
        val segments = oneBotSegments(raw.getValue("message")).map { segment ->
            if (segment.type == "at" && segment.data.text("qq") != "all" && raw.text("message_type") == "group") {
                // NapCat提及通常只有QQ号，需要查群成员才能显示名字；all代表全体成员，不查询个人信息。
                try {
                    val member = getGroupMember("onebot:${raw.requiredText("group_id")}", segment.data.requiredText("qq"))
                    segment.copy(data = JsonObject(segment.data + ("name" to JsonPrimitive(member.displayName))))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // 历史消息可能提及已退群的人，保留QQ号即可回放；实时消息仍交给入站重试处理。
                    if (!replay) throw error
                    segment
                }
            } else if (segment.type != "forward" || segment.data["content"] is JsonArray) segment
            else {
                val id = segment.data.requiredText("id")
                try {
                    val result = call("get_forward_msg", buildJsonObject {
                        put("id", id)
                        put("message_id", id)
                    }).jsonObject
                    val messages = result["messages"] ?: result["message"]?.jsonArray?.let { nodes ->
                        JsonArray(nodes.map { it.jsonObject.getValue("data") })
                    } ?: error("OneBot returned no forward messages")
                    segment.copy(data = JsonObject(segment.data + ("content" to messages)))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (!replay) throw error
                    oneBotSegment("text", "text" to "[合并转发内容不可用]")
                }
            }
        }
        return JsonObject(raw + buildJsonObject {
            put("sender", resolvedSender)
            put("message", oneBotJson.encodeToJsonElement(segments))
        })
    }

    private fun target(chatId: String): JsonObject {
        require(chatId in allowedChats) { "OneBot chat is not configured" }
        return buildJsonObject {
            if (chatId.startsWith("onebot:private:")) put("user_id", chatId.removePrefix("onebot:private:").toLong())
            else put("group_id", chatId.removePrefix("onebot:").toLong())
        }
    }

    private suspend fun call(action: String, params: JsonObject = JsonObject(emptyMap())): JsonElement =
        (client ?: throw OneBotApiException(action, null, "OneBot adapter is not running")).call(action, params)
}
