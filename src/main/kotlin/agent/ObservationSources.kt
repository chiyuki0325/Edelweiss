package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import java.util.PriorityQueue
import kotlin.time.Instant
import org.jetbrains.exposed.v1.jdbc.Database

/** 同一外部事件产生的资料与消息在归并时相邻，落盘后仍各占一条记录。 */
data class Observation(val at: Instant, val items: List<Item>) {
    constructor(at: Instant, item: Item) : this(at, listOf(item))
}

class ObservationContext internal constructor(
    val agentId: String,
    val lastCompactionId: Long?,
    internal val database: Database? = null,
) {
    private val callbacks = mutableListOf<() -> Unit>()

    fun afterCommit(action: () -> Unit) {
        callbacks.add(action)
    }

    internal fun committed() = callbacks.forEach { it() }
}

fun interface ObservationSource {
    /** 按来源内部顺序返回本次增量。时间只用于不同来源之间的选择。 */
    suspend fun observe(context: ObservationContext): List<Observation>
}

internal fun mergeObservations(batches: List<List<Observation>>): List<Item> {
    class Head(val source: Int, val remaining: Iterator<Observation>) {
        var current = remaining.next()
    }

    val heads = PriorityQueue(compareBy<Head> { it.current.at }.thenBy { it.source })
    batches.forEachIndexed { index, batch ->
        if (batch.isNotEmpty()) heads.add(Head(index, batch.iterator()))
    }
    return buildList {
        while (heads.isNotEmpty()) {
            val head = heads.remove()
            addAll(head.current.items)
            if (head.remaining.hasNext()) {
                head.current = head.remaining.next()
                heads.add(head)
            }
        }
    }
}

/** 一次观察使用开始时的挂载顺序。调用外部来源时不持锁。 */
internal class ObservationSources {
    private class Mount(val source: ObservationSource)
    private val sources = linkedMapOf<String, Mount>()

    fun mount(name: String, source: ObservationSource): AutoCloseable {
        require(name.isNotBlank())
        val mount = Mount(source)
        synchronized(sources) {
            require(name !in sources) { "Observation source already mounted: $name" }
            sources[name] = mount
        }
        return AutoCloseable { synchronized(sources) { sources.remove(name, mount) } }
    }

    fun mounted(name: String, source: ObservationSource) = synchronized(sources) { sources[name]?.source === source }

    fun unmount(name: String) = synchronized(sources) { sources.remove(name) != null }

    suspend fun observe(session: Session) {
        val snapshot = synchronized(sources) { sources.values.toList() }
        if (snapshot.isEmpty()) return
        session.appendObservation { context ->
            mergeObservations(snapshot.map { it.source.observe(context) })
        }
    }
}
