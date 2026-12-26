package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentEvent
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

@Serializable
internal data class Subscription(
    val type: String,
    val agentId: String? = null,
    val chatId: String? = null,
    val report: String? = null,
    val token: Long? = null,
    val hours: Int = 24,
    val before: Long? = null,
    val issues: Boolean = false,
)

/** 每条连接独立订阅。确认帧与数据帧在同一队列排队，序列化和网络写入都在发送协程中进行。 */
internal class InspectorConnection(
    private val chatId: String? = null,
    private val owner: (String) -> String? = { null },
    private val history: suspend (InspectorEvent) -> JsonObject? = { null },
    private val detach: (InspectorConnection) -> Unit,
) : AutoCloseable {
    private val agents = mutableSetOf<String>()
    private val chats = mutableSetOf<String>()
    private val outbox = Channel<suspend () -> JsonObject>(256)
    val frames = outbox.receiveAsFlow().map { it() }

    @Synchronized
    fun publish(update: InspectorEvent) {
        if (chatId != null && update.chatId != chatId) return
        val detailed = if (update.agentId != null) update.agentId in agents else update.chatId in chats
        if (!detailed && (update.type == "records" || update.event is AgentEvent.RequestDelta || update.scheduler != null)) return
        enqueue {
            val records = try {
                if (detailed && update.event != null) history(update) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoggerFactory.getLogger(javaClass).warn("Cannot load Inspector history for {}", update.agentId, e)
                buildJsonObject { put("unavailable", true) }
            }
            update.toJson(detailed, records)
        }
    }

    private var previousActivity = emptyMap<String, ActivityPreview>()

    fun activity(all: Map<String, ActivityPreview>, instanceChat: (String) -> String?) {
        val previews = if (chatId == null) all else all.filterKeys { instanceChat(it) == chatId }
        if (previousActivity == previews) return
        previousActivity = previews
        enqueue {
            buildJsonObject {
                put("type", "activity")
                put("activities", json(previews))
            }
        }
    }

    private var previousGraph: Topology? = null

    fun topology(all: Topology) {
        val graph = all.forChat(chatId)
        if (graph == previousGraph) return
        previousGraph = graph
        enqueue {
            buildJsonObject {
                put("type", "topology")
                put("topology", json(graph))
            }
        }
    }

    @Synchronized
    fun command(text: String, reportCommand: (Subscription) -> Unit = {}) {
        val command = try {
            inspectorJson.decodeFromString<Subscription>(text)
        } catch (_: SerializationException) {
            return errorReply("Invalid subscription JSON")
        }
        if (command.report != null) {
            if (chatId != null) return errorReply("Subscription not permitted")
            if (command.type == "refresh" && command.report == "system") return reportCommand(command)
            if (command.report !in setOf("system", "models", "requests") || command.token == null ||
                command.hours !in 1..720 || (command.before != null && command.before < 1) ||
                command.type !in setOf("subscribe", "unsubscribe")
            ) return errorReply("Invalid report subscription")
            return reportCommand(command)
        }
        val keys = when {
            command.agentId != null && command.chatId == null -> agents
            command.chatId != null && command.agentId == null -> chats
            else -> return errorReply("Specify exactly one of agentId or chatId")
        }
        val id = command.agentId ?: command.chatId!!
        if (id.isBlank()) return errorReply("Empty subscription id")
        if (chatId != null && command.type == "subscribe") {
            val target = command.agentId?.let(owner) ?: command.chatId
            if (target != chatId) return errorReply("Subscription not permitted")
        }
        val reply = when (command.type) {
            "subscribe" -> {
                keys.add(id)
                "subscribed"
            }
            "unsubscribe" -> {
                keys.remove(id)
                "unsubscribed"
            }
            else -> return errorReply("Expected subscribe or unsubscribe")
        }
        enqueue {
            buildJsonObject {
                put("type", reply)
                put("chatId", command.chatId)
                put("agentId", command.agentId)
            }
        }
    }

    private fun errorReply(message: String) = enqueue {
        buildJsonObject {
            put("type", "error")
            put("message", message)
        }
    }

    private fun enqueue(frame: suspend () -> JsonObject) {
        // 慢客户端需要重连并重新取得初始状态，不能让 agent 等待浏览器。
        if (outbox.trySend(frame).isFailure) outbox.close()
    }

    suspend fun serve(socket: DefaultWebSocketServerSession, reports: InspectorReports) = coroutineScope {
        data class ActiveReport(val token: Long, val job: Job)
        val jobs = mutableMapOf<String, ActiveReport>()
        val sender = launch {
            frames.collect { socket.send(it.toString()) }
            socket.close(CloseReason(1013, "Event queue full, reconnect and reload"))
        }
        try {
            for (frame in socket.incoming) {
                if (frame !is Frame.Text) {
                    socket.close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Expected JSON text"))
                    break
                }
                command(frame.readText()) { command ->
                    val name = requireNotNull(command.report)
                    if (command.type == "refresh") {
                        if (name == "system" && name in jobs) reports.refreshSystem()
                        return@command
                    }
                    val token = requireNotNull(command.token)
                    if (command.type == "unsubscribe" && jobs[name]?.token != token) return@command
                    jobs.remove(name)?.job?.cancel()
                    if (command.type == "unsubscribe") return@command
                    val job = launch {
                        reports.watch(command).collect { data ->
                            enqueue {
                                buildJsonObject {
                                    put("type", "report")
                                    put("token", token)
                                    put("data", data)
                                }
                            }
                        }
                    }
                    jobs[name] = ActiveReport(token, job)
                }
            }
        } finally {
            jobs.values.forEach { it.job.cancel() }
            sender.cancel()
        }
    }

    override fun close() {
        detach(this)
        outbox.cancel()
    }
}
