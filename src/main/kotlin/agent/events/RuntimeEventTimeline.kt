package ink.chyk.edelweiss.agent.events

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/** 运行时事件到达，已落盘并进入时间线，需要唤醒调度器。 */
data class RuntimeEventArrived(
    val eventId: Long,
    val type: String,
    override val seq: Long? = null,
    override val metadata: JsonObject = EMPTY_METADATA,
) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        put("seq", seq)
        if (metadata.isNotEmpty()) put("metadata", metadata)
        put("kind", "runtime")
        put("eventId", eventId)
        put("type", type)
    }
}

/** 运行时事件的存储抽象；持久化 agent 落库，纯内存 agent 只在内存发号。 */
interface RuntimeEventStore {
    suspend fun insert(agentId: String, payload: RuntimeEventPayload, at: Instant): RuntimeEvent

    suspend fun loadAfter(agentId: String, afterSeq: Long): List<RuntimeEvent>
}

/** 纯内存 agent 使用的运行时事件存储，与该 agent 共用 [Sequencer]。 */
class InMemoryRuntimeEventStore(
    private val sequencer: Sequencer,
) : RuntimeEventStore {
    private val nextId = AtomicLong(0L)

    override suspend fun insert(agentId: String, payload: RuntimeEventPayload, at: Instant): RuntimeEvent =
        RuntimeEvent(
            id = nextId.incrementAndGet(),
            seq = sequencer.next(),
            agentId = agentId,
            payload = payload,
            at = at,
        )

    override suspend fun loadAfter(agentId: String, afterSeq: Long): List<RuntimeEvent> = emptyList()
}

/**
 * 归属单个 [Agent] 的运行时事件时间线。
 *
 * 先写存储拿 `seq`、再追加内存时间线（调用方已持有或由 [publish] 申请历史锁），最后往 [arrivals]
 * 发射通知唤醒 [ink.chyk.edelweiss.agent.AgentScheduler]。
 */
class RuntimeEventTimeline(
    val agentId: String,
    private val store: RuntimeEventStore,
    private val clock: Clock = Clock.System,
) : Timeline {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val records = RecordTimeline<RuntimeEvent>()
    private val _arrivals = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 64)

    /** 新运行时事件落盘后发出的热流（`replay = 0`），供调度器订阅唤醒。 */
    val arrivals: SharedFlow<RuntimeEvent> = _arrivals.asSharedFlow()

    override fun entries(): List<RuntimeEvent> = records.entries()

    override fun compact(cutoffSeq: Long) {
        records.compact(cutoffSeq)
    }

    /** 冷启动恢复压缩切点之后的运行时事件。 */
    suspend fun restore(afterSeq: Long) {
        records.restore(store.loadAfter(agentId, afterSeq))
    }

    /**
     * 在已持有历史锁的前提下提交一条运行时事件：写库分配 `seq` 并追加到内存时间线。
     *
     * 调用方在锁内用完后，于锁外调用 [notifyArrival] 唤醒调度器。
     */
    internal suspend fun appendLocked(payload: RuntimeEventPayload, at: Instant = clock.now()): RuntimeEvent =
        store.insert(agentId, payload, at).also(records::append)

    /** 在历史锁外广播新事件给调度器。 */
    internal fun notifyArrival(event: RuntimeEvent) {
        if (!_arrivals.tryEmit(event)) {
            logger.warn("Runtime event arrival dropped: agentId={} eventId={} type={}", agentId, event.id, event.type)
        }
    }

    /** 完整投递一条运行时事件：加历史锁落盘追加，解锁后通知调度器。 */
    suspend fun publish(owner: Agent, payload: RuntimeEventPayload, at: Instant = clock.now()): RuntimeEvent {
        val event = owner.withHistoryLock { appendLocked(payload, at) }
        notifyArrival(event)
        return event
    }
}
