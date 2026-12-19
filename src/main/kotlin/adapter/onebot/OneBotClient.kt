package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.AttachmentSource
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.INBOUND_ARCHIVE_SIZE_LIMIT
import ink.chyk.edelweiss.adapter.InboundMediaProcessor
import ink.chyk.edelweiss.adapter.OutgoingMediaType
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.PlatformApiException
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.downloadUrl
import ink.chyk.edelweiss.adapter.markdown.PlainTextSegment
import ink.chyk.edelweiss.adapter.markdown.renderPlainTextSegments
import ink.chyk.edelweiss.adapter.onebot.persistence.OneBotInboxRepository
import ink.chyk.edelweiss.adapter.redactPlatformApiResult
import ink.chyk.edelweiss.adapter.redactSecrets
import ink.chyk.edelweiss.adapter.rejectSensitivePlatformApiParams
import ink.chyk.edelweiss.chat.model.*
import ink.chyk.edelweiss.config.OneBotConfig
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.Url
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/** 合并转发内容取不到时写进消息的占位文本；历史回放和降级入站共用。 */
private const val FORWARD_UNAVAILABLE_TEXT = "[合并转发内容不可用]"

private val ONEBOT_NATIVE_ACTION_NAME = Regex("^[a-z][a-z0-9_]*$")

/** 不接收 group_id / user_id 目标的 OneBot 11 action。 */
private val ONEBOT_TARGETLESS_ACTIONS = setOf(
    "get_login_info",
    "get_status",
    "get_version_info",
    "get_friend_list",
    "get_group_list",
    "get_msg",
    "get_forward_msg",
)

/** 返回凭据或会话数据的 action，不通过原生 API 工具暴露。 */
private val ONEBOT_FORBIDDEN_ACTIONS = setOf(
    "get_credentials",
    "get_cookies",
    "get_csrf_token",
)

private val IMAGE_ATTACHMENT_TYPES = setOf(
    ChatAttachmentType.PHOTO,
    ChatAttachmentType.STICKER,
    ChatAttachmentType.ANIMATION,
)

/** 重新解析后句柄保持不变的附件类型：图像段用 `fileName`、文件段用 `fileUuid` 和 `fileName` 做句柄键。 */
private val FILE_STABLE_ATTACHMENT_TYPES = IMAGE_ATTACHMENT_TYPES + ChatAttachmentType.DOCUMENT

/** 附件类型对应的 OneBot 媒体段类型，重解析消息时用来认段。 */
private val SEGMENT_TYPES = mapOf(
    ChatAttachmentType.PHOTO to setOf("image"),
    ChatAttachmentType.STICKER to setOf("image"),
    ChatAttachmentType.ANIMATION to setOf("image"),
    ChatAttachmentType.VOICE to setOf("record"),
    ChatAttachmentType.VIDEO to setOf("video"),
    ChatAttachmentType.DOCUMENT to setOf("file"),
)

/**
 * 入站归档整段回退的时限。
 *
 * 入站是同步等归档的，NapCat 卡住时不能把这条消息一直挂着；超时按归档失败处理，事件照常入站。
 * `download_attachment` 的按需下载不设时限，超过前台等待窗口的调用由框架转成后台任务。
 */
private val INBOUND_ARCHIVE_TIMEOUT = 5.minutes

class OneBotClient(
    private val config: OneBotConfig,
    private val allowedChats: Set<String>,
    private val inbox: OneBotInboxRepository,
    private val blockedUsers: BlockedUserPolicy,
    private val mediaProcessor: InboundMediaProcessor? = null,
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
                    ?.let(blockedUsers::redact)
                mapped?.let { event ->
                    mediaProcessor?.process(event, ::archivesInboundMedia) { attachment ->
                        withTimeoutOrNull(INBOUND_ARCHIVE_TIMEOUT) { downloadMedia(attachment) }
                            ?: error("OneBot inbound archiving timed out")
                    } ?: event
                }
            },
            transformDegraded = { raw, receivedAt ->
                OneBotEventMapper.map(hydrateMessage(raw, Hydration.NONE), receivedAt)
                    ?.let(blockedUsers::redact)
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

    //region 平台信息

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

    //endregion

    //region 发送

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

    //endregion

    //region 历史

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
            OneBotEventMapper.map(hydrateMessage(raw, Hydration.TOLERANT), now)
                ?.let(blockedUsers::redact)
        }.sortedBy { it.occurredAt }.takeLast(limit)
    }

    //endregion

    //region 原生 API

    /**
     * 调用当前聊天的 OneBot 11 API。
     *
     * 预处理在这里集中完成：action 名与禁用 action 校验、凭证类参数拒绝、当前目标
     * （群聊 group_id / 私聊 user_id）的补全与跨聊天拒绝。
     */
    suspend fun callPlatformApi(chatId: String, action: String, params: JsonObject): JsonElement {
        require(chatId in allowedChats) { "OneBot chat is not configured" }
        if (!ONEBOT_NATIVE_ACTION_NAME.matches(action)) {
            throw PlatformApiException("Invalid OneBot 11 action name: \"$action\"")
        }
        if (action in ONEBOT_FORBIDDEN_ACTIONS) {
            throw PlatformApiException("Refusing to call credential-returning OneBot action: \"$action\"")
        }
        rejectSensitivePlatformApiParams(params)
        val targeted = withOneBotTarget(chatId, action, params)
        return try {
            redactPlatformApiResult(call(action, targeted), listOf(config.accessToken))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw PlatformApiException(
                redactSecrets(error.message ?: "OneBot API call failed", listOf(config.accessToken)),
            )
        }
    }

    private fun withOneBotTarget(chatId: String, action: String, params: JsonObject): JsonObject {
        val privateChat = chatId.startsWith("onebot:private:")
        if (privateChat) {
            if ("group_id" in params) {
                throw PlatformApiException(
                    "group_id is not available in a private chat; call_platform_api only operates on the current chat",
                )
            }
            val currentUserId = chatId.removePrefix("onebot:private:")
            val existing = params["user_id"]
            if (existing != null && normalizeOneBotTarget(existing, privateChat = true) != currentUserId) {
                throw PlatformApiException(
                    "user_id refers to another chat; call_platform_api only operates on the current chat",
                )
            }
            if (existing != null) {
                return JsonObject(params + ("user_id" to JsonPrimitive(currentUserId.toLong())))
            }
            if (action in ONEBOT_TARGETLESS_ACTIONS) return params
            return JsonObject(params + ("user_id" to JsonPrimitive(currentUserId.toLong())))
        }

        val currentGroupId = chatId.removePrefix("onebot:")
        val existing = params["group_id"]
        if (existing != null && normalizeOneBotTarget(existing, privateChat = false) != currentGroupId) {
            throw PlatformApiException(
                "group_id refers to another chat; call_platform_api only operates on the current chat",
            )
        }
        if (existing != null) {
            return JsonObject(params + ("group_id" to JsonPrimitive(currentGroupId.toLong())))
        }
        if (action in ONEBOT_TARGETLESS_ACTIONS) return params
        return JsonObject(params + ("group_id" to JsonPrimitive(currentGroupId.toLong())))
    }

    private fun normalizeOneBotTarget(value: JsonElement, privateChat: Boolean): String {
        val primitive = value as? JsonPrimitive
            ?: throw PlatformApiException("Invalid OneBot target")
        val raw = primitive.content
        val stripped = when {
            privateChat && raw.startsWith("onebot:private:") -> raw.removePrefix("onebot:private:")
            !privateChat && raw.startsWith("onebot:") && !raw.startsWith("onebot:private:") ->
                raw.removePrefix("onebot:")
            else -> raw
        }
        if (!Regex("^[1-9]\\d*$").matches(stripped)) {
            throw PlatformApiException("Invalid OneBot target: \"$raw\"")
        }
        return stripped
    }

    //endregion

    //region 附件取回

    /**
     * 按 `fileRef` 回平台取附件字节，依次试句柄、重解析消息、图片 URL 三条路。
     *
     * QQ 的平台回退全都压在 NapCat 进程内的两张表上：消息哈希反查表（5000 条、按插入顺序淘汰、重启即失，
     * scratchpad/NapCatQQ/packages/napcat-common/src/message-unique.ts:97-108、16-29）和文件句柄表
     * （5000 条、24 小时滑动过期、重启即失，packages/napcat-common/src/file-uuid.ts:84、101、21-33）。
     * 所以先试句柄；句柄被挤掉时重新解析消息还能拿到新句柄；图片还可以换新 rkey 直接下，这条路不碰 NapCat 的进程内状态。
     *
     * 三步都失败时抛异常，信息里带上每一步的原始报错，供调用方记日志。
     */
    suspend fun downloadMedia(attachment: ChatAttachment): ByteArray {
        val ref = requireNotNull(attachment.fileRef) { "Missing OneBot file reference" }
        ref.text("file")?.takeIf { it.startsWith("base64://") }?.let {
            return decodeMedia(it.removePrefix("base64://"))
        }
        val failures = mutableListOf<String>()

        // 一、用入站时记下的句柄。
        val handle = ref.text("file")
        if (handle == null) {
            failures += "handle: fileRef has no file"
        } else {
            try {
                return downloadByHandle(attachment, handle)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failures += "handle: ${error.message ?: error::class.simpleName}"
            }
        }

        // 二、重新解析原消息，拿新的句柄再试一次。
        val messageId = ref.text("messageId")
        if (messageId == null) {
            failures += "get_msg: fileRef has no messageId"
        } else {
            var reparseFailure: String? = null
            val refiled = try {
                reparseMediaFile(messageId, attachment, ref)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reparseFailure = "get_msg: ${error.message ?: error::class.simpleName}"
                null
            }
            if (refiled == null) {
                failures += reparseFailure ?: "get_msg: no single media segment matched this attachment"
            } else {
                try {
                    return downloadByHandle(attachment, refiled)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failures += "handle from get_msg: ${error.message ?: error::class.simpleName}"
                }
            }
        }

        // 三、图片换新 rkey 或直接下原地址。
        if (attachment.type in IMAGE_ATTACHMENT_TYPES) {
            try {
                return downloadImage(attachment)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failures += "url: ${error.message ?: error::class.simpleName}"
            }
        }

        error("OneBot could not retrieve the attachment: ${failures.joinToString("; ")}")
    }

    /**
     * 用句柄调流式下载。
     *
     * 语音走 `download_file_record_stream`，由 NapCat 用 ffmpeg 转成 mp3，我们不必在本机解 silk；
     * 其余类型走 `download_file_stream`。两者把文件按 base64 分块推回来，而不是给一个 NapCat 本机的路径
     * （scratchpad/NapCatQQ/packages/napcat-onebot/action/stream/BaseDownloadStream.ts:39-78、
     * action/stream/DownloadFileRecordStream.ts:44-62）。
     */
    private suspend fun downloadByHandle(attachment: ChatAttachment, file: String): ByteArray {
        val transport = client ?: throw OneBotApiException("download", null, "OneBot adapter is not running")
        val record = attachment.type == ChatAttachmentType.VOICE
        val params = buildJsonObject {
            put("file", file)
            if (record) put("out_format", "mp3")
        }
        val action = if (record) "download_file_record_stream" else "download_file_stream"
        return transport.callStream(action, params)
    }

    /**
     * 重新解析原消息，在媒体段里找这个附件的新句柄。
     *
     * 图片段用 `fileName` 当句柄键，文件段用 `fileUuid` 和 `fileName` 各存一个键，所以这两类重新解析后 `file` 不变，
     * 靠 `file` 就能认出是哪一段；语音和视频的 `file` 每次解析都是新生成的随机 UUID，只能靠段类型和 `file_size` 认
     * （scratchpad/NapCatQQ/packages/napcat-onebot/api/msg.ts:130-141、174-175、504、521）。
     * 命中 0 段或多段都放弃这一步。
     */
    private suspend fun reparseMediaFile(messageId: String, attachment: ChatAttachment, ref: JsonObject): String? {
        val size = ref.text("fileSize")
        val file = ref.text("file")
        val candidates = oneBotSegments(call("get_msg", buildJsonObject { put("message_id", messageId) })
            .jsonObject.getValue("message"))
            .filter { segment ->
                segment.type in SEGMENT_TYPES.getValue(attachment.type) &&
                    if (attachment.type in FILE_STABLE_ATTACHMENT_TYPES) segment.data.text("file") == file
                    else segment.data.text("file_size") == size
            }
        return candidates.singleOrNull()?.data?.text("file")?.takeUnless { it.startsWith("base64://") }
    }

    /**
     * 用 url 取图片字节，这一步只对图片做。
     *
     * NT v2 图片是 `https://multimedia.nt.qq.com.cn/download?appid={1406|1407}&fileid={fileid}&rkey={rkey}`，
     * rkey 由 NapCat 按需现取（scratchpad/NapCatQQ/packages/napcat-core/apis/file.ts:316-334）。重签失败就下入站时那个地址。
     */
    private suspend fun downloadImage(attachment: ChatAttachment): ByteArray {
        val url = attachment.fileRef?.text("url") ?: error("fileRef has no url")
        val parameters = runCatching { Url(url).parameters }.getOrNull()
        val appid = parameters?.get("appid")
        val fileId = parameters?.get("fileid")
        if (appid == null || fileId == null) return downloadUrl(url)
        return try {
            downloadUrl(signedImageUrl(appid, fileId))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            downloadUrl(url)
        }
    }

    /**
     * 取新 rkey 拼 NT v2 图片地址。
     *
     * `get_rkey` 返回 `[{type, rkey, created_at, ttl}, ...]`，appid 1406 用 private、1407 用 group；
     * 服务端给的 rkey 开头带 6 个字符的 `&rkey=`，拼地址时要去掉
     * （scratchpad/NapCatQQ/packages/napcat-onebot/action/packet/GetRkeyEx.ts:31-39、
     * packages/napcat-core/apis/file.ts:351-352、374-380）。
     */
    private suspend fun signedImageUrl(appid: String, fileId: String): String {
        val type = when (appid) {
            "1406" -> "private"
            "1407" -> "group"
            else -> error("Unsupported NT v2 image appid: $appid")
        }
        val rkey = call("get_rkey").jsonArray
            .map { it.jsonObject }
            .firstOrNull { it.text("type") == type }
            ?.text("rkey")?.removePrefix("&rkey=")
            ?: error("get_rkey returned no $type rkey")
        return "https://multimedia.nt.qq.com.cn/download?appid=$appid&fileid=$fileId&rkey=$rkey"
    }

    /**
     * OneBot 侧入站归档的范围：所有媒体类型，含群文件，不超过 [INBOUND_ARCHIVE_SIZE_LIMIT]。
     *
     * 群文件事后要靠 NapCat 进程内那张句柄表才取得回，重启后同样没有路；文件夹有层级，列根目录也找不到子目录里的文件。
     * 归档要等 NapCat 把文件下到它自己的机器上再分块推回来，所以超过上限的留给 `download_attachment` 按需取。
     */
    private fun archivesInboundMedia(attachment: ChatAttachment): Boolean {
        val size = attachment.fileRef?.text("fileSize")?.toLongOrNull()
        return size == null || size <= INBOUND_ARCHIVE_SIZE_LIMIT
    }

    //endregion

    //region 媒体编码与事件补全

    private suspend fun encodeMedia(source: AttachmentSource): String = withContext(Dispatchers.IO) {
        val output = ByteArrayOutputStream()
        source.openStream().use { input ->
            Base64.getEncoder().wrap(output).use { encoded -> input.copyTo(encoded) }
        }
        "base64://${output.toString(Charsets.US_ASCII)}"
    }

    private fun decodeMedia(value: String): ByteArray = Base64.getDecoder().decode(value)

    /** 事件补全的程度：补全失败怎么处理，以及要不要发起平台查询。 */
    private enum class Hydration {
        /** 实时入站：查询平台，失败就抛给入站重试。 */
        FULL,
        /** 历史回放：查询平台，失败就按事件自带的字段回放。 */
        TOLERANT,
        /** 降级入站：不发起任何平台查询，只用事件自带的字段；纯本地处理，耗时有界。 */
        NONE,
    }

    private suspend fun hydrateMessage(raw: JsonObject, hydration: Hydration = Hydration.FULL): JsonObject {
        if (raw.text("post_type") !in setOf("message", "message_sent")) return raw
        val sender = raw["sender"] as? JsonObject ?: JsonObject(emptyMap())
        val senderId = raw.text("user_id") ?: sender.text("user_id")
        val source = raw["raw"] as? JsonObject
        val remark = if (hydration == Hydration.NONE || senderId == null || senderId == raw.text("self_id")) null else try {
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
                if (hydration == Hydration.NONE) return@map segment
                try {
                    val member = getGroupMember("onebot:${raw.requiredText("group_id")}", segment.data.requiredText("qq"))
                    segment.copy(data = JsonObject(segment.data + ("name" to JsonPrimitive(member.displayName))))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // 历史消息可能提及已退群的人，保留QQ号即可回放；实时消息仍交给入站重试处理。
                    if (hydration == Hydration.FULL) throw error
                    segment
                }
            } else if (segment.type != "forward" || segment.data["content"] is JsonArray) segment
            else if (hydration == Hydration.NONE) oneBotSegment("text", "text" to FORWARD_UNAVAILABLE_TEXT)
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
                    if (hydration == Hydration.FULL) throw error
                    oneBotSegment("text", "text" to FORWARD_UNAVAILABLE_TEXT)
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

    //endregion
}
