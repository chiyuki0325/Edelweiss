package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

interface AgentMailboxStore {
    suspend fun insert(from: String, to: String, type: AgentMessageType, content: String): AgentMessage

    /** 创建时在持有者名下登记局部 ID。省略时用任务信的主键分配 sa-数字。 */
    suspend fun insertTask(
        from: String,
        content: String,
        metadata: JsonObject = EMPTY_METADATA,
        localId: String? = null,
    ): AgentMessage

    /** 恢复指定收件人尚未压缩的来信。 */
    suspend fun load(agentId: String, after: Long): List<AgentMessage>

    /** 某个持有者名下的子代理 id：from_agent = ownerId 且 type = task 的那些 to_agent。 */
    suspend fun childIds(ownerId: String): Set<String>
}

/** 纯内存的收件箱存储，供测试与非持久化场景使用。 */
class InMemoryAgentMailboxStore(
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
        localId: String?,
    ): AgentMessage = mutex.withLock {
        val id = nextId.incrementAndGet()
        val childId = allocateChildId(from, localId, id) { target ->
            messages.any { it.type == AgentMessageType.TASK && it.to == target }
        }
        val message = AgentMessage(
            id = id,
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
        mutex.withLock { messages.filter { it.to == agentId && it.id > after } }

    override suspend fun childIds(ownerId: String): Set<String> = mutex.withLock {
        messages
            .filter { it.from == ownerId && it.type == AgentMessageType.TASK }
            .map { it.to }
            .toSet()
    }
}
