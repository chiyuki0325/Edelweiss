package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

interface AgentMailboxStore {
    /** 写一行并返回；seq 由全局时钟在同一事务里发放。 */
    suspend fun insert(from: String, to: String, type: AgentMessageType, content: String): AgentMessage

    /** 写 task 行：先插占位行拿到主键，回填 to_agent，同一事务；返回这封任务信。 */
    suspend fun insertTask(from: String, content: String, metadata: JsonObject = EMPTY_METADATA): AgentMessage

    /** 恢复指定收件人尚未压缩的来信。 */
    suspend fun load(agentId: String, after: Long): List<AgentMessage>

    /** 某个持有者名下的子代理 id：from_agent = ownerId 且 type = task 的那些 to_agent。 */
    suspend fun childIds(ownerId: String): Set<String>
}

/** 纯内存的收件箱存储，供测试与非持久化场景使用。 */
class InMemoryAgentMailboxStore(
    private val sequencer: Sequencer = InMemorySequencer(),
    private val clock: Clock = Clock.System,
) : AgentMailboxStore {
    private val mutex = Mutex()
    private val nextId = AtomicLong(0L)
    private val messages = ArrayList<AgentMessage>()

    override suspend fun insert(
        from: String,
        to: String,
        type: AgentMessageType,
        content: String,
    ): AgentMessage = mutex.withLock {
        val message = AgentMessage(
            id = nextId.incrementAndGet(),
            seq = sequencer.next(),
            from = from,
            to = to,
            type = type,
            metadata = messages.firstOrNull {
                it.type == AgentMessageType.TASK && it.to == from && it.from == to
            }?.metadata ?: EMPTY_METADATA,
            content = content,
            at = clock.now(),
        )
        messages += message
        message
    }

    override suspend fun insertTask(
        from: String,
        content: String,
        metadata: JsonObject,
    ): AgentMessage = mutex.withLock {
        val id = nextId.incrementAndGet()
        val childId = "sa-$id"
        val message = AgentMessage(
            id = id,
            seq = sequencer.next(),
            from = from,
            to = childId,
            type = AgentMessageType.TASK,
            metadata = metadata,
            content = content,
            at = clock.now(),
        )
        messages += message
        message
    }

    override suspend fun load(agentId: String, after: Long): List<AgentMessage> =
        mutex.withLock { messages.filter { it.to == agentId && it.seq > after } }

    override suspend fun childIds(ownerId: String): Set<String> = mutex.withLock {
        messages
            .filter { it.from == ownerId && it.type == AgentMessageType.TASK }
            .map { it.to }
            .toSet()
    }
}

/** 在收件方的 AgentContext 锁内写信、领号并更新内存。 */
class AgentInboxTimeline(
    private val agentId: String,
    private val parentId: String?,
    private val store: AgentMailboxStore,
) : Timeline {
    private val records = RecordTimeline<AgentMessage>()

    @Volatile
    internal var latestArrivalSeq = 0L
        private set

    suspend fun restore(cutoff: Long) {
        val messages = store.load(agentId, cutoff)
        records.restore(messages.map { it.copy(parentId = parentId) })
        latestArrivalSeq = messages.lastOrNull { it.from != parentId }?.seq ?: 0L
    }

    internal suspend fun deliver(from: String, type: AgentMessageType, content: String): AgentMessage {
        val message = store.insert(from, agentId, type, content)
        records.append(message.copy(parentId = parentId))
        if (from != parentId) latestArrivalSeq = message.seq
        return message
    }

    override fun entries() = records.entries()
    override fun compact(cutoffSeq: Long) = records.compact(cutoffSeq)
}
