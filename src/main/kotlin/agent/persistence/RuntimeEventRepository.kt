package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.events.RuntimeEvent
import ink.chyk.edelweiss.agent.events.RuntimeEventCodec
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.events.RuntimeEventStore
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.RuntimeEventsTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class RuntimeEventRepository(
    private val database: Database,
) : RuntimeEventStore {
    override suspend fun insert(
        agentId: String,
        payload: RuntimeEventPayload,
        at: Instant,
    ): RuntimeEvent = withContext(Dispatchers.IO) {
        val encoded = RuntimeEventCodec.encode(payload)
        transaction(database) {
            val id = RuntimeEventsTable.insert {
                it[RuntimeEventsTable.agentId] = agentId
                it[type] = payload.type
                it[RuntimeEventsTable.payload] = encoded
                it[atNs] = at.toEpochNanos()
            }[RuntimeEventsTable.id]
            RuntimeEvent(
                id = id,
                agentId = agentId,
                payload = payload,
                at = at,
            )
        }
    }

    override suspend fun loadAfter(
        agentId: String,
        afterId: Long,
    ): List<RuntimeEvent> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            RuntimeEventsTable.selectAll()
                .where { RuntimeEventsTable.agentId eq agentId }
                .andWhere { RuntimeEventsTable.id greater afterId }
                .orderBy(RuntimeEventsTable.id to SortOrder.ASC)
                .toList()
        }
        rows.map(::toRecord)
    }

    private fun toRecord(row: ResultRow): RuntimeEvent = RuntimeEvent(
        id = row[RuntimeEventsTable.id],
        agentId = row[RuntimeEventsTable.agentId],
        payload = RuntimeEventCodec.decode(row[RuntimeEventsTable.type], row[RuntimeEventsTable.payload]),
        at = instantFromEpochNanos(row[RuntimeEventsTable.atNs]),
    )
}
