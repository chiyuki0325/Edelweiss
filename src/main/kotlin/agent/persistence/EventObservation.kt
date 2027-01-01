package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.Observation
import ink.chyk.edelweiss.agent.ObservationContext
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.database.tables.ObservationCursorsTable as Cursors
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsert

/** 每路只用自己的事件 ID 拉取增量。内存来源的进度随实例释放。 */
internal class EventObservation<T>(
    private val name: String,
    private val persistent: Boolean,
    private val load: suspend (Long) -> List<T>,
    private val id: (T) -> Long,
    private val project: (T) -> Observation,
) : ObservationSource {
    @Volatile var observedThrough = 0L
        private set

    override suspend fun observe(context: ObservationContext): List<Observation> {
        val cursor = if (persistent) {
            checkNotNull(context.database)
            Cursors.select(Cursors.cursor).where {
                (Cursors.agentId eq context.agentId) and (Cursors.sourceName eq name)
            }.singleOrNull()?.get(Cursors.cursor) ?: 0L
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
        context.afterCommit { observedThrough = through }
        return events.map(project)
    }
}
