package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.config.OneBotConfig
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

internal class OneBotTransport(
    private val config: OneBotConfig,
    private val onEvent: suspend (JsonObject, Instant) -> Unit,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 一条待完成的请求。普通 action 只有最终响应；流式 action 还带着已经收到的分片包。 */
    private class Exchange {
        val response = CompletableDeferred<JsonElement>()
        val stream = ArrayList<JsonObject>()
    }

    private class Connection(val socket: DefaultWebSocketServerSession, val selfId: String) {
        val connectedAtMs = Clock.System.now().toEpochMilliseconds()
        val pending = ConcurrentHashMap<String, Exchange>()
    }

    private val connection = AtomicReference<Connection?>()
    private val engine = embeddedServer(CIO, host = config.host, port = config.port) {
        install(WebSockets) {
            pingPeriod = 20.seconds
            timeout = 20.seconds
            maxFrameSize = Long.MAX_VALUE
        }
        install(createApplicationPlugin("OneBotAuthorization") {
            onCall { call ->
                val actual = call.request.headers[HttpHeaders.Authorization].orEmpty().toByteArray()
                val expected = "Bearer ${config.accessToken}".toByteArray()
                when {
                    !MessageDigest.isEqual(actual, expected) -> call.respond(HttpStatusCode.Unauthorized)
                    call.request.headers["X-Client-Role"]?.let { !it.equals("Universal", true) } == true ->
                        call.respond(HttpStatusCode.BadRequest, "Universal connection required")
                    call.request.headers["X-Self-ID"]?.matches(Regex("""[1-9]\d*""")) != true ->
                        call.respond(HttpStatusCode.BadRequest, "X-Self-ID required")
                    isConnected -> call.respond(HttpStatusCode.Conflict)
                }
            }
        })
        routing {
            webSocket("/") {
                val current = Connection(this, call.request.headers["X-Self-ID"]!!)
                if (!connection.compareAndSet(null, current)) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Already connected"))
                    return@webSocket
                }
                logger.info("OneBot connected")
                try {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        // 名称和转发内容还要通过API补齐，接收时间在这些网络请求之前记录。
                        val receivedAt = Clock.System.now()
                        val envelope = oneBotJson.parseToJsonElement(frame.readText()).jsonObject
                        if (envelope.text("post_type") != null) {
                            require(envelope.requiredText("self_id") == current.selfId) { "OneBot self ID mismatch" }
                            onEvent(envelope, receivedAt)
                        } else {
                            val echo = envelope.text("echo") ?: continue
                            val pending = current.pending.remove(echo) ?: continue
                            val data = envelope["data"] ?: JsonNull
                            if (data is JsonObject && data.text("type") == "stream") {
                                pending.stream += data
                                current.pending[echo] = pending
                                continue
                            }
                            complete(pending.response, data, envelope.text("status"), envelope.text("retcode")?.toIntOrNull())
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    logger.warn("OneBot connection closed after invalid input or transport failure")
                } finally {
                    connection.compareAndSet(current, null)
                    failPending(current)
                    logger.info("OneBot disconnected")
                }
            }
        }
    }

    val connectedAtMs: Long? get() = connection.get()?.connectedAtMs
    val isConnected: Boolean get() = connectedAtMs != null
    val selfId: String? get() = connection.get()?.selfId

    fun start() {
        engine.start(wait = false)
        logger.info("OneBot listening on {}:{}", config.host, config.port)
    }

    suspend fun call(action: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
        val current = connection.get() ?: throw OneBotApiException(action, null, "OneBot is disconnected")
        val echo = UUID.randomUUID().toString()
        val exchange = Exchange()
        current.pending[echo] = exchange
        try {
            check(connection.get() === current) { "OneBot is disconnected" }
            return withTimeout(config.requestTimeoutSec * 1000) {
                send(current, action, params, echo)
                exchange.response.await()
            }
        } catch (error: OneBotApiException) {
            throw OneBotApiException(action, error.retcode, error.message ?: "OneBot API failed")
        } catch (_: TimeoutCancellationException) {
            throw OneBotApiException(action, null, "OneBot request timed out; operation outcome may be unknown")
        } finally {
            current.pending.remove(echo)
            exchange.response.cancel()
        }
    }

    /**
     * 调用流式 action，把所有 `file_chunk` 分片按 `index` 拼成字节返回。
     *
     * NapCat 把文件下载到自己机器上后，用若干 `{"type":"stream","data_type":"file_chunk"}` 包把分块以 base64 推回来，
     * 最后才发 `{"type":"response"}` 结案；分片包和最终响应带同一个 echo，也包在 `status: "ok"` 的信封里
     * （scratchpad/NapCatQQ/packages/napcat-onebot/action/stream/BaseDownloadStream.ts:80-101、
     * action/stream/DownloadFileStream.ts:46-62、network/websocket-server.ts:195-197）。
     *
     * 这里不设时限：入站归档由调用方包一层总时限，按需下载靠框架把慢调用转成后台任务。
     */
    suspend fun callStream(action: String, params: JsonObject = JsonObject(emptyMap())): ByteArray {
        val current = connection.get() ?: throw OneBotApiException(action, null, "OneBot is disconnected")
        val echo = UUID.randomUUID().toString()
        val exchange = Exchange()
        current.pending[echo] = exchange
        try {
            check(connection.get() === current) { "OneBot is disconnected" }
            send(current, action, params, echo)
            val completion = exchange.response.await() as? JsonObject
            if (completion?.text("type") != "response") {
                throw OneBotApiException(action, null, "OneBot stream ended without a completion packet")
            }
            val chunks = exchange.stream
                .filter { it.text("data_type") == "file_chunk" }
                .sortedBy { it.text("index")?.toIntOrNull() ?: Int.MAX_VALUE }
            val output = ByteArrayOutputStream()
            for (chunk in chunks) {
                val encoded = chunk.text("data") ?: continue
                output.write(Base64.getDecoder().decode(encoded))
            }
            val bytes = output.toByteArray()
            val expected = completion.text("total_bytes")?.toLongOrNull()
            if (expected != null && expected != bytes.size.toLong()) {
                throw OneBotApiException(action, null, "OneBot stream delivered ${bytes.size} bytes, expected $expected")
            }
            return bytes
        } catch (error: OneBotApiException) {
            throw OneBotApiException(action, error.retcode, error.message ?: "OneBot API failed")
        } finally {
            current.pending.remove(echo)
            exchange.response.cancel()
        }
    }

    private suspend fun send(current: Connection, action: String, params: JsonObject, echo: String) {
        current.socket.send(buildJsonObject {
            put("action", action)
            put("params", params)
            put("echo", echo)
        }.toString())
    }

    private fun complete(response: CompletableDeferred<JsonElement>, data: JsonElement, status: String?, retcode: Int?) {
        if (status == "ok" && retcode == 0) {
            response.complete(data)
        } else {
            response.completeExceptionally(OneBotApiException("response", retcode, "OneBot API failed (retcode=$retcode)"))
        }
    }

    private fun failPending(current: Connection) {
        current.pending.values.forEach { exchange ->
            exchange.response.completeExceptionally(
                OneBotApiException("connection", null, "OneBot disconnected; operation outcome may be unknown"),
            )
        }
        current.pending.clear()
    }

    override fun close() {
        connection.getAndSet(null)?.let { failPending(it) }
        engine.stop(0, 1_000)
    }
}
