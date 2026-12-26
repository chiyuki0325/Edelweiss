package ink.chyk.edelweiss.integrations.jsbridge

import ink.chyk.edelweiss.config.JsBridgeConfig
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Instant

class JsRpcException(val code: String, message: String) : Exception(message)

class JsBridgeClient(private val config: JsBridgeConfig) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val json = Json { ignoreUnknownKeys = true }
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

    private val connected = MutableStateFlow<Long?>(null)
    val connectedAtMs = connected.asStateFlow()
    internal val key get() = config.key
    private var job: Job? = null
    private val listeners = ConcurrentHashMap<String, Channel<Pair<JsonObject, Instant>>>()

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = CoroutineScope(Dispatchers.IO).launch { runConnection() }
    }

    @Synchronized
    fun stop() {
        runBlocking { job?.cancelAndJoin() }
        job = null
    }

    suspend fun listen(module: String, onEvent: suspend (JsonObject, Instant) -> Unit) {
        val events = Channel<Pair<JsonObject, Instant>>(256)
        check(listeners.putIfAbsent(module, events) == null) { "Duplicate listener for $module" }
        try {
            for ((event, receivedAt) in events) onEvent(event, receivedAt)
        } finally {
            listeners.remove(module, events)
            events.cancel()
        }
    }

    //region 连接与分发

    private suspend fun runConnection() = coroutineScope {
        while (isActive) {
            try {
                http.webSocket(
                    urlString = config.wsUrl,
                    request = { header("Authorization", "Bearer ${config.key}") },
                ) {
                    val current = Connection(this)
                    connection = current
                    connected.value = current.connectedAtMs
                    logger.info("JS bridge connected")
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
                                            JsRpcException(
                                                error.getValue("code").jsonPrimitive.content,
                                                error.getValue("message").jsonPrimitive.content,
                                            )
                                        )
                                    } else pending.complete(envelope["result"] ?: JsonNull)
                                }
                                "event" -> {
                                    val module = envelope.getValue("module").jsonPrimitive.content
                                    val events = listeners[module] ?: continue
                                    if (events.trySend(envelope to receivedAt).isFailure) {
                                        events.close(IllegalStateException("$module event consumer is too slow"))
                                    }
                                }
                            }
                        }
                    } finally {
                        current.active.set(false)
                        connection = null
                        connected.value = null
                        current.pending.values.forEach {
                            it.completeExceptionally(JsRpcException("DISCONNECTED", "Bridge disconnected; operation outcome may be unknown"))
                        }
                        current.pending.clear()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                logger.warn("JS bridge connection failed; reconnecting in 3 seconds")
            }
            delay(3_000)
        }
    }

    //endregion

    suspend fun call(module: String, method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
        val current = connection ?: throw JsRpcException("DISCONNECTED", "Bridge is not connected")
        val id = UUID.randomUUID().toString()
        val response = CompletableDeferred<JsonElement>()
        current.pending[id] = response
        try {
            if (!current.active.get()) throw JsRpcException("DISCONNECTED", "Bridge is not connected")
            return withTimeout(config.requestTimeoutSec * 1000) {
                current.socket.send(buildJsonObject {
                    put("type", "request")
                    put("id", id)
                    put("module", module)
                    put("method", method)
                    put("params", params)
                }.toString())
                response.await()
            }
        } catch (error: TimeoutCancellationException) {
            throw JsRpcException("TIMEOUT", "Bridge request timed out; operation outcome may be unknown")
        } finally {
            current.pending.remove(id)
            response.cancel()
        }
    }

    suspend fun upload(path: String, params: JsonObject, openStream: () -> InputStream): JsonElement {
        if (connected.value == null) throw JsRpcException("DISCONNECTED", "Bridge is not connected")
        val url = URLBuilder(config.wsUrl).apply {
            protocol = if (protocol.name == "wss") URLProtocol.HTTPS else URLProtocol.HTTP
            appendPathSegments(path)
        }.buildString()
        try {
            return withTimeout(config.requestTimeoutSec * 1000) {
                withContext(Dispatchers.IO) {
                    openStream().use { input ->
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
                                throw JsRpcException(
                                    error.getValue("code").jsonPrimitive.content,
                                    error.getValue("message").jsonPrimitive.content,
                                )
                            }
                            if (!response.status.isSuccess()) throw JsRpcException(
                                "HTTP_ERROR", "Bridge upload failed (HTTP ${response.status.value})",
                            )
                            envelope.getValue("result")
                        } finally {
                            channel.cancel(null)
                        }
                    }
                }
            }
        } catch (error: TimeoutCancellationException) {
            throw JsRpcException("TIMEOUT", "Bridge request timed out; operation outcome may be unknown")
        }
    }

    override fun close() {
        stop()
        http.close()
    }
}
