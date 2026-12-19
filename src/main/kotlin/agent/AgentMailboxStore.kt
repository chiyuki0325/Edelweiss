package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.AgentMessageRepository
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 收件箱时间线在压缩检查点里使用的固定 key。 */
const val AGENT_MESSAGES_TIMELINE_KEY: String = "agent_messages"

/**
 * agent 收件箱的读写接口。
 *
 * 每个 agent 恰好一个收件箱，就是 `agent_messages` 表里 `to_agent` 等于它 id 的那些行。
 * 持久化实现交给数据库仓库；压缩游标由每条收件箱时间线自己持有。
 */
interface AgentMailboxStore {
    /** 写一行并返回；seq 由全局时钟在同一事务里发放。 */
    suspend fun insert(from: String, to: String, type: AgentMessageType, content: String): AgentMessage

    /** 写 task 行：先插占位行拿到主键，回填 to_agent，同一事务；返回新子代理的 id。 */
    suspend fun insertTask(from: String, content: String): String

    /** 某个 agent 的收件箱时间线；parentId 是它的父代理，渲染 from 时用。 */
    fun inbox(agentId: String, parentId: String?): CompactableTimeline

    /** 某个持有者名下的子代理 id：from_agent = ownerId 且 type = task 的那些 to_agent。 */
    suspend fun childIds(ownerId: String): Set<String>
}

/** 持久化到数据库的收件箱存储。 */
class PersistentAgentMailboxStore(
    private val repository: AgentMessageRepository,
) : AgentMailboxStore {
    override suspend fun insert(
        from: String,
        to: String,
        type: AgentMessageType,
        content: String,
    ): AgentMessage = repository.insert(from, to, type, content)

    override suspend fun insertTask(from: String, content: String): String =
        repository.insertTask(from, content)

    override fun inbox(agentId: String, parentId: String?): CompactableTimeline =
        AgentInboxTimeline(agentId, parentId) { cursor -> repository.loadAfter(agentId, cursor) }

    override suspend fun childIds(ownerId: String): Set<String> = repository.childIds(ownerId)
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
            content = content,
            at = clock.now(),
        )
        messages += message
        message
    }

    override suspend fun insertTask(from: String, content: String): String = mutex.withLock {
        val id = nextId.incrementAndGet()
        val childId = "sa-$id"
        messages += AgentMessage(
            id = id,
            seq = sequencer.next(),
            from = from,
            to = childId,
            type = AgentMessageType.TASK,
            content = content,
            at = clock.now(),
        )
        childId
    }

    override fun inbox(agentId: String, parentId: String?): CompactableTimeline =
        AgentInboxTimeline(agentId, parentId) { cursor ->
            mutex.withLock {
                messages
                    .filter { it.to == agentId }
                    .filter { message -> cursor == null || message.seq > cursor.seq }
                    .sortedBy { it.seq }
            }
        }

    override suspend fun childIds(ownerId: String): Set<String> = mutex.withLock {
        messages
            .filter { it.from == ownerId && it.type == AgentMessageType.TASK }
            .map { it.to }
            .toSet()
    }
}

/**
 * 一个 agent 的收件箱时间线。
 *
 * 每次读取最新行，不缓存数据；游标只在本时间线内存里随检查点推进。
 */
private class AgentInboxTimeline(
    private val agentId: String,
    private val parentId: String?,
    private val loadAfter: suspend (TimelineCursor?) -> List<AgentMessage>,
) : CompactableTimeline {
    override val key: String get() = AGENT_MESSAGES_TIMELINE_KEY

    private val mutex = Mutex()
    private var cursor: TimelineCursor? = null

    private suspend fun load(cursor: TimelineCursor?): List<AgentMessage> =
        loadAfter(cursor).map { message ->
            if (parentId == null) message else message.copy(parentId = parentId)
        }

    override suspend fun currentEntries(): List<TimelineEntry> = mutex.withLock {
        load(cursor)
    }

    override suspend fun prepareCompaction(
        after: TimelineCursor?,
        previousState: kotlinx.serialization.json.JsonElement?,
    ): CompactionSession {
        val entries = mutex.withLock {
            load(cursor).filter { TimelineCursor.of(it.seq).isAfter(after) }
        }
        return object : CompactionSession {
            override val candidates: List<TimelineSliceCandidate> = entries.map { message ->
                TimelineSliceCandidate(
                    cursor = TimelineCursor.of(message.seq),
                    estimatedTokens = TokenEstimator.estimateEntry(message),
                )
            }

            override fun slice(upTo: TimelineCursor, skipUpTo: TimelineCursor?): PreparedTimelineSlice =
                PreparedTimelineSlice(
                    newCursor = upTo,
                    entries = entries.filter {
                        val entryCursor = TimelineCursor.of(it.seq)
                        entryCursor.isAfter(skipUpTo) && entryCursor <= upTo
                    },
                )
        }
    }

    override suspend fun applyCheckpoint(
        cursor: TimelineCursor?,
        state: kotlinx.serialization.json.JsonElement?,
    ) {
        if (cursor == null) return
        mutex.withLock {
            this.cursor = TimelineCursor.advance(this.cursor, cursor)
        }
    }
}
