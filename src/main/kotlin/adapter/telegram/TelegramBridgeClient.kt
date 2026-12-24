package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.adapter.AttachmentSource
import ink.chyk.edelweiss.config.TelegramConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Instant

class TelegramRpcException(val code: String, message: String) : Exception(message)

class TelegramBridgeClient(private val config: TelegramConfig) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    internal val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient(Java) {
        engine {
            protocolVersion = java.net.http.HttpClient.Version.HTTP_1_1
        }
        install(WebSockets) {
            pingIntervalMillis = 20_000
            maxFrameSize = Long.MAX_VALUE
        }
    }
    private class Connection(val socket: DefaultWebSocketSession) {
        val connectedAtMs = Clock.System.now().toEpochMilliseconds()
        val active = AtomicBoolean(true)
        val pending = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    }

    @Volatile
    private var connection: Connection? = null

    val connectedAtMs: Long? get() = connection?.takeIf { it.active.get() }?.connectedAtMs
    val isConnected: Boolean get() = connectedAtMs != null

    suspend fun run(onEvent: suspend (JsonObject, Instant) -> Unit) {
        coroutineScope {
            val events = Channel<Pair<JsonObject, Instant>>(256)
            val consumer = launch {
                for ((event, receivedAt) in events) onEvent(event, receivedAt)
            }
            try {
                while (isActive) {
                    try {
                        http.webSocket(
                            urlString = config.wsUrl,
                            request = { header("Authorization", "Bearer ${config.key}") },
                        ) {
                            val current = Connection(this)
                            connection = current
                            logger.info("Telegram bridge connected")
                            try {
                                for (frame in incoming) {
                                    if (frame !is Frame.Text) continue
                                    val receivedAt = Clock.System.now()
                                    val envelope = json.parseToJsonElement(frame.readText()).jsonObject
                                    when (envelope["type"]?.jsonPrimitive?.content) {
                                        "response" -> {
                                            val id = envelope.getValue("id").jsonPrimitive.content
                                            val pending = current.pending.remove(id) ?: continue
                                            val error = envelope["error"]?.jsonObject
                                            if (error != null) {
                                                pending.completeExceptionally(
                                                    TelegramRpcException(
                                                        error.getValue("code").jsonPrimitive.content,
                                                        error.getValue("message").jsonPrimitive.content,
                                                    )
                                                )
                                            } else pending.complete(envelope["result"] ?: JsonNull)
                                        }
                                        "event" -> {
                                            check(events.trySend(envelope to receivedAt).isSuccess) {
                                                "Telegram event consumer is too slow"
                                            }
                                        }
                                    }
                                }
                            } finally {
                                current.active.set(false)
                                connection = null
                                current.pending.values.forEach {
                                    it.completeExceptionally(TelegramRpcException("DISCONNECTED", "Bridge disconnected; operation outcome may be unknown"))
                                }
                                current.pending.clear()
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        logger.warn("Telegram bridge connection failed; reconnecting in 3 seconds")
                    }
                    delay(3_000)
                }
            } finally {
                events.close()
                consumer.cancelAndJoin()
            }
        }
    }

    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
        val current = connection ?: throw TelegramRpcException("DISCONNECTED", "Bridge is not connected")
        val id = UUID.randomUUID().toString()
        val response = CompletableDeferred<JsonElement>()
        current.pending[id] = response
        try {
            if (!current.active.get()) throw TelegramRpcException("DISCONNECTED", "Bridge is not connected")
            return withTimeout(config.requestTimeoutSec * 1000) {
                current.socket.send(buildJsonObject {
                    put("type", "request")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                }.toString())
                response.await()
            }
        } catch (error: TimeoutCancellationException) {
            throw TelegramRpcException("TIMEOUT", "Bridge request timed out; operation outcome may be unknown")
        } finally {
            current.pending.remove(id)
            response.cancel()
        }
    }

    suspend fun sendMedia(params: JsonObject, source: AttachmentSource): JsonElement {
        if (!isConnected) throw TelegramRpcException("DISCONNECTED", "Bridge is not connected")
        val url = URLBuilder(config.wsUrl).apply {
            protocol = if (protocol.name == "wss") URLProtocol.HTTPS else URLProtocol.HTTP
            appendPathSegments("media")
        }.buildString()
        try {
            return withTimeout(config.requestTimeoutSec * 1000) {
                withContext(Dispatchers.IO) {
                    source.openStream().use { input ->
                        val channel = input.toByteReadChannel(coroutineContext)
                        try {
                            val response = http.post(url) {
                                header(HttpHeaders.Authorization, "Bearer ${config.key}")
                                setBody(MultiPartFormDataContent(formData {
                                    append("params", params.toString())
                                    append("file", ChannelProvider { channel }, Headers.build {
                                        append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                        append(HttpHeaders.ContentDisposition, "filename=\"attachment\"")
                                    })
                                }))
                            }
                            val envelope = json.parseToJsonElement(response.bodyAsText()).jsonObject
                            envelope["error"]?.jsonObject?.let { error ->
                                throw TelegramRpcException(
                                    error.getValue("code").jsonPrimitive.content,
                                    error.getValue("message").jsonPrimitive.content,
                                )
                            }
                            if (!response.status.isSuccess()) throw TelegramRpcException(
                                "HTTP_ERROR", "Bridge media request failed (HTTP ${response.status.value})",
                            )
                            envelope.getValue("result")
                        } finally {
                            channel.cancel(null)
                        }
                    }
                }
            }
        } catch (error: TimeoutCancellationException) {
            throw TelegramRpcException("TIMEOUT", "Bridge request timed out; operation outcome may be unknown")
        }
    }

    override fun close() = http.close()
}
