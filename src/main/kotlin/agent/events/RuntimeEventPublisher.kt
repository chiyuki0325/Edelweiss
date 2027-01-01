package ink.chyk.edelweiss.agent.events

import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

data class RuntimeEventArrived(
    val eventId: Long,
    val type: String,
    override val metadata: JsonObject = EMPTY_METADATA,
) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        if (metadata.isNotEmpty()) put("metadata", metadata)
        put("kind", "runtime")
        put("eventId", eventId)
        put("type", type)
    }
}

/** 运行时事件的存储抽象；持久化 agent 落库，纯内存 agent 只在内存发号。 */
interface RuntimeEventStore {
    suspend fun insert(agentId: String, payload: RuntimeEventPayload, at: Instant): RuntimeEvent

    suspend fun loadAfter(agentId: String, afterId: Long): List<RuntimeEvent>
}

/** 纯内存 agent 使用的运行时事件存储。 */
class InMemoryRuntimeEventStore : RuntimeEventStore {
    private val records = mutableListOf<RuntimeEvent>()
    private val mutex = Mutex()

    override suspend fun insert(agentId: String, payload: RuntimeEventPayload, at: Instant): RuntimeEvent =
        mutex.withLock {
            RuntimeEvent(records.size + 1L, agentId, payload, at).also(records::add)
        }

    override suspend fun loadAfter(agentId: String, afterId: Long): List<RuntimeEvent> = mutex.withLock {
        records.filter { it.agentId == agentId && it.id > afterId }
    }
}

/**
 *
 * 发射通知唤醒 [ink.chyk.edelweiss.agent.AgentScheduler]。
 */
class RuntimeEventPublisher(
    val agentId: String,
    private val store: RuntimeEventStore,
    private val clock: Clock = Clock.System,
    private val onArrival: (RuntimeEvent) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val _arrivals = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 64)

    /** 新运行时事件落盘后发出的热流（`replay = 0`）。 */
    val arrivals: SharedFlow<RuntimeEvent> = _arrivals.asSharedFlow()

    internal suspend fun append(payload: RuntimeEventPayload, at: Instant = clock.now()): RuntimeEvent =
        store.insert(agentId, payload, at)

    /** 通知唤醒源并广播事件。 */
    internal fun notifyArrival(event: RuntimeEvent) {
        onArrival(event)
        if (!_arrivals.tryEmit(event)) {
            logger.warn("Runtime event arrival dropped: agentId={} eventId={} type={}", agentId, event.id, event.type)
        }
    }

    /** 完整投递一条运行时事件：落盘后通知调度器。 */
    suspend fun publish(payload: RuntimeEventPayload, at: Instant = clock.now()): RuntimeEvent {
        val event = append(payload, at)
        notifyArrival(event)
        return event
    }
}
