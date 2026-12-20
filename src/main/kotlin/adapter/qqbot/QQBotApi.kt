package ink.chyk.edelweiss.adapter.qqbot

import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.config.QQBotConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** QQ 官方 Bot 的 OpenAPI 调用失败；[code] 是平台业务错误码，[httpStatus] 是 HTTP 状态码。 */
class QQBotApiException(
    message: String,
    val code: Int? = null,
    val httpStatus: Int? = null,
) : Exception(message)

/**
 * QQ 官方 Bot 的 HTTP 侧。
 *
 * access_token 由 AppID / AppSecret 换取，默认两小时有效，提前一分钟刷新。
 * 消息、富媒体和群信息接口都使用 `Authorization: QQBot <access_token>`。
 */
class QQBotApi(
    private val config: QQBotConfig,
    private val http: HttpClient,
) {
    private val baseUrl = config.apiBaseUrl.trimEnd('/')
    private val tokenMutex = Mutex()
    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenExpiresAtMs = 0L

    suspend fun getToken(): String {
        val now = System.currentTimeMillis()
        cachedToken?.takeIf { now < tokenExpiresAtMs - TOKEN_REFRESH_AHEAD_MS }?.let { return it }
        return tokenMutex.withLock {
            val current = System.currentTimeMillis()
            cachedToken?.takeIf { current < tokenExpiresAtMs - TOKEN_REFRESH_AHEAD_MS }?.let { return@withLock it }
            fetchToken()
        }
    }

    fun invalidateToken() {
        cachedToken = null
        tokenExpiresAtMs = 0L
    }

    suspend fun getGatewayUrl(): String {
        val data = requestJson("GET", "/gateway", token = getToken(), timeoutMs = apiTimeoutMs())
        return data.jsonObject.text("url")?.takeIf { it.isNotBlank() }
            ?: throw QQBotApiException("QQ Bot gateway response has no url")
    }

    suspend fun getMe(): ChatUser {
        val data = requestJson("GET", "/users/@me", token = getToken(), timeoutMs = apiTimeoutMs())
        val me = qqBotJson.decodeFromJsonElement<QQBotMe>(data)
        return ChatUser(
            id = me.id,
            displayName = me.username.ifBlank { me.id },
            isBot = me.bot,
            username = me.username.ifBlank { null },
        )
    }

    suspend fun getGroupName(groupOpenid: String): String? {
        val data = requestJson("GET", "/v2/groups/$groupOpenid/info", token = getToken(), timeoutMs = apiTimeoutMs())
        return qqBotJson.decodeFromJsonElement<QQBotGroupInfo>(data).groupName?.takeIf { it.isNotBlank() }
    }

    suspend fun getUserName(userOpenid: String): String? {
        val data = requestJson("GET", "/v2/users/$userOpenid/info", token = getToken(), timeoutMs = apiTimeoutMs())
        return qqBotJson.decodeFromJsonElement<QQBotUserInfo>(data).username?.takeIf { it.isNotBlank() }
    }

    suspend fun sendMessage(chatId: String, body: JsonObject): QQBotMessageResponse {
        val data = requestJson("POST", messagePath(chatId), body, token = getToken(), timeoutMs = apiTimeoutMs())
        return qqBotJson.decodeFromJsonElement<QQBotMessageResponse>(data)
    }

    /**
     * 上传一个附件并返回可用于 `msg_type=7` 的 file_info。
     *
     * 不超过 5 MiB 的文件直接 Base64 上传；更大的文件走 upload_prepare / 分片 PUT /
     * upload_part_finish / 合并四步。两条路径都只使用当前 chat 对应的单聊或群聊上传接口。
     */
    suspend fun uploadMedia(chatId: String, fileType: Int, fileName: String?, bytes: ByteArray): QQBotUploadResponse {
        require(bytes.isNotEmpty()) { "QQ Bot attachment is empty" }
        val name = fileName?.takeIf { it.isNotBlank() } ?: defaultFileName(fileType)
        return if (bytes.size <= MAX_BASE64_UPLOAD_BYTES) {
            uploadBase64(chatId, fileType, name, bytes)
        } else {
            uploadChunked(chatId, fileType, name, bytes)
        }
    }

    private suspend fun uploadBase64(
        chatId: String,
        fileType: Int,
        fileName: String,
        bytes: ByteArray,
    ): QQBotUploadResponse {
        val body = buildJsonObject {
            put("file_type", fileType)
            put("file_name", fileName)
            put("file_data", Base64.getEncoder().encodeToString(bytes))
            put("srv_send_msg", false)
        }
        return decodeUpload(requestJson("POST", filesPath(chatId), body, token = getToken(), timeoutMs = uploadTimeoutMs()))
    }

    private suspend fun uploadChunked(
        chatId: String,
        fileType: Int,
        fileName: String,
        bytes: ByteArray,
    ): QQBotUploadResponse {
        val prepareBody = buildJsonObject {
            put("file_type", fileType)
            put("file_name", fileName)
            put("file_size", bytes.size)
            put("md5", md5Hex(bytes))
            put("sha1", sha1Hex(bytes))
            put("md5_10m", md5Hex(bytes.copyOf(minOf(bytes.size, MD5_10M_BYTES))))
        }
        val prepared = qqBotJson.decodeFromJsonElement<QQBotUploadPrepareResponse>(
            requestJson("POST", uploadPreparePath(chatId), prepareBody, token = getToken(), timeoutMs = uploadTimeoutMs()),
        )
        val blockSize = prepared.blockSize
        require(blockSize > 0) { "QQ Bot upload_prepare returned invalid block_size: $blockSize" }
        for (part in prepared.parts) {
            val offset = (part.index - 1).toLong() * blockSize
            if (offset >= bytes.size) continue
            val length = minOf(blockSize, bytes.size - offset).toInt()
            val partBytes = bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            putPart(part.presignedUrl, partBytes)
            val finishBody = buildJsonObject {
                put("upload_id", prepared.uploadId)
                put("part_index", part.index)
                put("block_size", length)
                put("md5", md5Hex(partBytes))
            }
            requestJson("POST", uploadPartFinishPath(chatId), finishBody, token = getToken(), timeoutMs = uploadTimeoutMs())
        }
        val completeBody = buildJsonObject { put("upload_id", prepared.uploadId) }
        return decodeUpload(requestJson("POST", filesPath(chatId), completeBody, token = getToken(), timeoutMs = uploadTimeoutMs()))
    }

    private suspend fun putPart(url: String, bytes: ByteArray) {
        try {
            val response = withTimeout(uploadTimeoutMs()) {
                http.put(url) { setBody(bytes) }
            }
            response.bodyAsText()
            if (!response.status.isSuccess()) {
                throw QQBotApiException(
                    "QQ Bot media part upload failed (HTTP ${response.status.value})",
                    httpStatus = response.status.value,
                )
            }
        } catch (error: TimeoutCancellationException) {
            throw QQBotApiException("QQ Bot media part upload timed out")
        } catch (error: CancellationException) {
            throw error
        } catch (error: QQBotApiException) {
            throw error
        } catch (error: Exception) {
            throw QQBotApiException("QQ Bot media part upload failed: ${error.message ?: error::class.simpleName}")
        }
    }

    private fun decodeUpload(element: JsonElement): QQBotUploadResponse {
        val upload = qqBotJson.decodeFromJsonElement<QQBotUploadResponse>(element)
        require(upload.fileInfo.isNotBlank()) { "QQ Bot upload response has no file_info" }
        return upload
    }

    private suspend fun fetchToken(): String {
        val body = buildJsonObject {
            put("appId", config.appId)
            put("clientSecret", config.appSecret)
        }
        val data = requestJson("POST", "/app/getAppAccessToken", body, token = null, timeoutMs = tokenTimeoutMs())
        val objectData = data.jsonObject
        val token = objectData.text("access_token")
            ?: throw QQBotApiException(
                objectData.text("message") ?: "QQ Bot access_token response has no access_token",
                code = objectData.text("code")?.toIntOrNull(),
            )
        val expiresIn = objectData["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: DEFAULT_TOKEN_TTL_SECONDS
        cachedToken = token
        tokenExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000
        return token
    }

    private suspend fun requestJson(
        method: String,
        path: String,
        body: JsonObject? = null,
        token: String?,
        timeoutMs: Long,
    ): JsonElement {
        val (response, text) = try {
            withTimeout(timeoutMs) {
                val result = http.request(baseUrl + path) {
                    this.method = HttpMethod.parse(method)
                    token?.let { header(HttpHeaders.Authorization, "QQBot $it") }
                    body?.let {
                        contentType(ContentType.Application.Json)
                        setBody(it.toString())
                    }
                }
                result to result.bodyAsText()
            }
        } catch (error: TimeoutCancellationException) {
            throw QQBotApiException("QQ Bot API request timed out")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw QQBotApiException("QQ Bot API request failed: ${error.message ?: error::class.simpleName}")
        }
        if (!response.status.isSuccess()) {
            if (response.status.value == 401 && token != null) invalidateToken()
            throw parseError(response.status.value, text)
        }
        if (text.isBlank()) return JsonNull
        val parsed = try {
            qqBotJson.parseToJsonElement(text)
        } catch (_: Exception) {
            throw QQBotApiException("QQ Bot API returned invalid JSON (HTTP ${response.status.value})")
        }
        if (parsed is JsonObject) {
            val errorCode = parsed.text("err_code")?.toIntOrNull() ?: parsed.text("code")?.toIntOrNull()
            if (errorCode != null && errorCode != 0) {
                val message = parsed.text("message") ?: parsed.text("msg")
                    ?: "QQ Bot API request failed (code $errorCode)"
                throw QQBotApiException(message, code = errorCode, httpStatus = response.status.value)
            }
        }
        return parsed
    }

    private fun parseError(status: Int, text: String): QQBotApiException {
        val body = runCatching { qqBotJson.parseToJsonElement(text).jsonObject }.getOrNull()
        val code = body?.text("code")?.toIntOrNull() ?: body?.text("err_code")?.toIntOrNull()
        val message = body?.text("message") ?: body?.text("msg") ?: "QQ Bot API request failed (HTTP $status)"
        return QQBotApiException(message, code = code, httpStatus = status)
    }

    private fun messagePath(chatId: String): String {
        val (scope, target) = scopeAndTarget(chatId)
        return if (scope == "group") "/v2/groups/$target/messages" else "/v2/users/$target/messages"
    }

    private fun filesPath(chatId: String): String {
        val (scope, target) = scopeAndTarget(chatId)
        return if (scope == "group") "/v2/groups/$target/files" else "/v2/users/$target/files"
    }

    private fun uploadPreparePath(chatId: String): String {
        val (scope, target) = scopeAndTarget(chatId)
        return if (scope == "group") "/v2/groups/$target/upload_prepare" else "/v2/users/$target/upload_prepare"
    }

    private fun uploadPartFinishPath(chatId: String): String {
        val (scope, target) = scopeAndTarget(chatId)
        return if (scope == "group") "/v2/groups/$target/upload_part_finish" else "/v2/users/$target/upload_part_finish"
    }

    private fun scopeAndTarget(chatId: String): Pair<String, String> {
        val scope = when {
            chatId.startsWith("qqbot:group:") -> "group"
            chatId.startsWith("qqbot:c2c:") -> "c2c"
            else -> throw IllegalArgumentException("Unsupported QQ Bot chat ID: $chatId")
        }
        val target = chatId.removePrefix("qqbot:$scope:")
        require(target.isNotBlank()) { "Missing QQ Bot target in chat ID: $chatId" }
        return scope to target
    }

    private fun tokenTimeoutMs(): Long = minOf(config.requestTimeoutSec, 10L).seconds.inWholeMilliseconds
    private fun apiTimeoutMs(): Long = config.requestTimeoutSec.seconds.inWholeMilliseconds
    private fun uploadTimeoutMs(): Long = maxOf(config.requestTimeoutSec, 120L).seconds.inWholeMilliseconds

    private fun defaultFileName(fileType: Int): String = when (fileType) {
        1 -> "image"
        2 -> "video"
        3 -> "voice"
        else -> "file"
    }

    private fun md5Hex(bytes: ByteArray): String = digestHex("MD5", bytes)
    private fun sha1Hex(bytes: ByteArray): String = digestHex("SHA-1", bytes)

    private fun digestHex(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    private companion object {
        const val TOKEN_REFRESH_AHEAD_MS = 60_000L
        const val DEFAULT_TOKEN_TTL_SECONDS = 7200L
        const val MAX_BASE64_UPLOAD_BYTES = 5 * 1024 * 1024
        const val MD5_10M_BYTES = 10_002_432
    }
}
