package ink.chyk.edelweiss.adapter.qqbot

import ink.chyk.edelweiss.chat.model.ChatUser
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/** 配置或账号层面的不可恢复错误，例如开放平台不再允许当前 intents。 */
class QQBotFatalException(message: String) : Exception(message)

/**
 * QQ 官方 Bot 的 WebSocket 网关连接。
 *
 * 频道（guild）不在此适配器范围内。
 * 连接维护 token 鉴权、心跳、断线重连和 session 恢复；READY 后缓存 session_id 与最新 s，
 * 重连时优先 RESUME，服务端判定 session 不可恢复时再重新 IDENTIFY。
 */
internal class QQBotGateway(
    private val api: QQBotApi,
    private val http: HttpClient,
    private val onDispatch: suspend (String, JsonObject) -> Unit,
    private val onReady: (ChatUser) -> Unit,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private var intents = GROUP_AND_C2C_INTENTS or GROUP_MEMBER_EVENT
    @Volatile private var sessionId: String? = null
    @Volatile private var lastSeq: Long? = null
    @Volatile var connectedAtMs: Long? = null
        private set

    suspend fun run() {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val result = try {
                connectOnce()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("QQ Bot gateway connection failed: {}", error.message ?: error::class.simpleName)
                GatewayClose(null, false)
            } finally {
                connectedAtMs = null
            }
            if (!currentCoroutineContext().isActive) break

            when (result.code) {
                4004 -> {
                    logger.info("QQ Bot token rejected; refreshing before reconnect")
                    api.invalidateToken()
                }

                4006, 4007 -> {
                    logger.info("QQ Bot session is no longer valid; re-identifying")
                    clearSession()
                }

                4914, 4915 -> {
                    if (intents == GROUP_AND_C2C_INTENTS) throw QQBotFatalException(
                        "QQ Bot intents are not allowed by the current application (close code ${result.code})",
                    )
                    logger.warn("QQ Bot intents rejected ({}), retrying without GROUP_MEMBER_EVENT", result.code)
                    intents = GROUP_AND_C2C_INTENTS
                    clearSession()
                }
            }

            if (result.established) attempt = 0 else attempt++
            val delayMs = when {
                result.code == 4008 -> 60_000L
                result.established -> 1_000L
                else -> RECONNECT_DELAYS[minOf(attempt - 1, RECONNECT_DELAYS.lastIndex)]
            }
            delay(delayMs)
        }
    }

    private suspend fun connectOnce(): GatewayClose {
        val gatewayUrl = api.getGatewayUrl()
        var closeCode: Int? = null

        try {
            http.webSocket(urlString = gatewayUrl) {
                var heartbeatJob: Job? = null
                val awaitingAck = AtomicBoolean(false)
                try {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val payload = qqBotJson.parseToJsonElement(frame.readText()).jsonObject
                        val op = payload.text("op")?.toIntOrNull() ?: continue
                        val s = payload.text("s")?.toLongOrNull()
                        val eventType = payload.text("t")
                        val data = payload["d"]

                        if (op == 0) {
                            if (s != null) lastSeq = s
                            when (eventType) {
                                "READY" -> {
                                    val ready = qqBotJson.decodeFromJsonElement<QQBotReadyData>(
                                        requireNotNull(data) { "QQ Bot READY has no data" },
                                    )
                                    sessionId = ready.sessionId
                                    connectedAtMs = Clock.System.now().toEpochMilliseconds()
                                    ready.user?.let { user ->
                                        onReady(
                                            ChatUser(
                                                id = user.id,
                                                displayName = user.username.ifBlank { user.id },
                                                isBot = user.bot,
                                                username = user.username.ifBlank { null },
                                            ),
                                        )
                                    }
                                    logger.info("QQ Bot gateway ready")
                                }

                                "RESUMED" -> {
                                    connectedAtMs = Clock.System.now().toEpochMilliseconds()
                                    logger.info("QQ Bot gateway resumed")
                                }

                                else -> {
                                    if (eventType != null && data is JsonObject) {
                                        try {
                                            onDispatch(eventType, data)
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: Exception) {
                                            logger.error("QQ Bot event handler failed: type={}", eventType, error)
                                        }
                                    }
                                }
                            }
                            continue
                        }

                        when (op) {
                            1 -> Unit

                            7 -> {
                                closeCode = 4009
                                close(CloseReason(4009.toShort(), "gateway requested reconnect"))
                                break
                            }

                            9 -> {
                                val resumable = (data as? JsonPrimitive)?.booleanOrNull ?: false
                                if (!resumable) clearSession()
                                closeCode = 4009
                                close(CloseReason(4009.toShort(), "invalid session"))
                                break
                            }

                            10 -> {
                                val hello = qqBotJson.decodeFromJsonElement<QQBotHelloData>(
                                    requireNotNull(data) { "QQ Bot HELLO has no data" },
                                )
                                val interval = hello.heartbeatInterval
                                if (interval <= 0) {
                                    logger.error("QQ Bot HELLO returned invalid heartbeat interval: {}", interval)
                                    close(CloseReason(1002.toShort(), "invalid heartbeat interval"))
                                    break
                                }
                                heartbeatJob?.cancel()
                                val token = api.getToken()
                                val currentSession = sessionId
                                val currentSeq = lastSeq
                                if (currentSession != null && currentSeq != null) {
                                    send(
                                        buildJsonObject {
                                            put("op", 6)
                                            put("d", buildJsonObject {
                                                put("token", "QQBot $token")
                                                put("session_id", currentSession)
                                                put("seq", currentSeq)
                                            })
                                        }.toString(),
                                    )
                                } else {
                                    send(
                                        buildJsonObject {
                                            put("op", 2)
                                            put("d", buildJsonObject {
                                                put("token", "QQBot $token")
                                                put("intents", intents)
                                                put("shard", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(1)) })
                                                put("properties", buildJsonObject {
                                                    put("\$os", System.getProperty("os.name").lowercase())
                                                    put("\$browser", "edelweiss")
                                                    put("\$device", "edelweiss")
                                                })
                                            })
                                        }.toString(),
                                    )
                                }
                                awaitingAck.set(false)
                                heartbeatJob = launch {
                                    while (isActive) {
                                        delay(interval)
                                        if (!awaitingAck.compareAndSet(false, true)) {
                                            logger.warn("QQ Bot heartbeat ACK timed out; reconnecting")
                                            close(CloseReason(4009.toShort(), "heartbeat ACK timeout"))
                                            break
                                        }
                                        send(
                                            buildJsonObject {
                                                put("op", 1)
                                                put("d", lastSeq?.let(::JsonPrimitive) ?: JsonNull)
                                            }.toString(),
                                        )
                                    }
                                }
                            }

                            11 -> awaitingAck.set(false)
                        }
                    }
                    if (closeCode == null) {
                        closeCode = withTimeoutOrNull(1_000) { closeReason.await()?.code?.toInt() }
                    }
                } finally {
                    heartbeatJob?.cancel()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("QQ Bot gateway connection ended: {}", error.message ?: error::class.simpleName)
        }
        return GatewayClose(closeCode, connectedAtMs != null)
    }

    private fun clearSession() {
        sessionId = null
        lastSeq = null
    }

    private data class GatewayClose(val code: Int?, val established: Boolean)

    private companion object {
        const val GROUP_MEMBER_EVENT = 1L shl 24
        const val GROUP_AND_C2C_INTENTS = 1L shl 25
        val RECONNECT_DELAYS = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000, 60_000)
    }
}
