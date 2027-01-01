package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.Observation
import ink.chyk.edelweiss.agent.ObservationContext
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.WakeSource
import ink.chyk.edelweiss.agent.WakeState
import ink.chyk.edelweiss.database.tables.ObservationCursorsTable as Cursors
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

/** 每路只用自己的事件 ID 拉取增量。内存来源的进度随实例释放。 */
internal class EventObservation<T>(
    val name: String,
    private val persistent: Boolean,
    private val restorePending: Boolean,
    private val load: suspend (Long) -> List<T>,
    private val id: (T) -> Long,
    private val reason: (T) -> RunTrigger,
    private val project: (T) -> Observation,
) : ObservationSource, WakeSource {
    private val pending = TreeMap<Long, RunTrigger>()
    private val status = MutableStateFlow<WakeState>(WakeState.Idle)
    override val state = status.asStateFlow()
    @Volatile private var observedThrough = 0L

    @Synchronized
    fun notifyArrival(event: T) {
        val key = id(event)
        if (key <= observedThrough || key in pending) return
        pending[key] = reason(event)
        publish()
    }

    @Synchronized
    private fun committed(through: Long) {
        if (through <= observedThrough) return
        observedThrough = through
        val covered = pending.headMap(through, true)
        if (covered.isEmpty()) return
        covered.clear()
        publish()
    }

    private fun publish() {
        status.value = if (pending.isEmpty()) WakeState.Idle else WakeState.Ready(pending.values.toList())
    }

    private fun cursor(agentId: String): Long =
        Cursors.select(Cursors.cursor).where {
            (Cursors.agentId eq agentId) and (Cursors.sourceName eq name)
        }.singleOrNull()?.get(Cursors.cursor) ?: 0L

    suspend fun restore(agentId: String, database: Database) {
        if (!persistent) return
        val through = withContext(Dispatchers.IO) { transaction(database) { cursor(agentId) } }
        committed(through)
        if (!restorePending) return
        val events = load(through)
        synchronized(this) {
            for (event in events) {
                val key = id(event)
                if (key > observedThrough) pending[key] = reason(event)
            }
            publish()
        }
    }

    override suspend fun observe(context: ObservationContext): List<Observation> {
        val cursor = if (persistent) {
            checkNotNull(context.database)
            cursor(context.agentId)
        } else observedThrough
        val events = load(cursor)
        val through = events.lastOrNull()?.let(id) ?: cursor
        if (persistent && through > cursor) {
            Cursors.upsert {
                it[agentId] = context.agentId
                it[sourceName] = name
                it[Cursors.cursor] = through
            }
        }
        context.afterCommit { committed(through) }
        return events.map(project)
    }
}
