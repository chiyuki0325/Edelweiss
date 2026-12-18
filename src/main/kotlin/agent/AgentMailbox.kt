package ink.chyk.edelweiss.agent

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 往持有者收件箱投信的入口。
 *
 * 一个持有者一个信箱，子代理拿到的就是这个对象的引用；持有者手里是子代理的 id。
 * 信箱的树和 agent 的树同形。
 */
class AgentMailbox(
    val ownerId: String,
    internal val store: AgentMailboxStore,
) {
    private val arrivalsFlow = MutableSharedFlow<AgentMessage>(extraBufferCapacity = 64)

    /** 发给持有者的新消息，replay = 0；持有者的调度器订阅它。 */
    val arrivals: Flow<AgentMessage> = arrivalsFlow.asSharedFlow()

    private val children = ConcurrentHashMap.newKeySet<String>()
    private val loadMutex = Mutex()

    @Volatile
    private var childrenLoaded = false

    private val latestPostedSeq = AtomicLong(Long.MIN_VALUE)
    private val settledReadSeq = AtomicLong(Long.MIN_VALUE)

    /** 是否有写进来还没被持有者 `COMPLETED` 运行读完的信；为 true 时持有者不可淘汰。 */
    val hasUnreadArrivals: Boolean get() = latestPostedSeq.get() > settledReadSeq.get()

    /** 持有者名下的子代理 id；第一次调用时读库，之后常驻内存。 */
    suspend fun childIds(): Set<String> {
        if (!childrenLoaded) {
            loadMutex.withLock {
                if (!childrenLoaded) {
                    children += store.childIds(ownerId)
                    childrenLoaded = true
                }
            }
        }
        return children.toSet()
    }

    /** 登记一个新子代理；写在 task 行之后。 */
    fun addChild(childId: String) {
        require(childId.isNotBlank()) { "childId must not be blank" }
        children += childId
    }

    /** 持有者以 `COMPLETED` 结算一轮后推进已读水位（闭区间）。 */
    fun markReadUpTo(seq: Long) {
        settledReadSeq.accumulateAndGet(seq, ::maxOf)
    }

    /** 投一封信给持有者；from 必须是持有者的某个子代理。先写表，再发热流。 */
    suspend fun post(from: String, type: AgentMessageType, content: String): AgentMessage {
        require(from in childIds()) {
            "Agent $from is not a subagent of mailbox owner $ownerId"
        }
        val message = store.insert(from = from, to = ownerId, type = type, content = content)
        latestPostedSeq.accumulateAndGet(message.seq, ::maxOf)
        arrivalsFlow.emit(message)
        return message
    }
}
