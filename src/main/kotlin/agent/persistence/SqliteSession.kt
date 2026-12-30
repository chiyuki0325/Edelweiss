package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionContext
import ink.chyk.edelweiss.agent.session.SessionEntry
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.session.SessionRecord
import ink.chyk.edelweiss.agent.session.validate
import ink.chyk.edelweiss.database.tables.SessionEntriesTable as Entries
import ink.chyk.edelweiss.llm.LlmJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

private const val MODEL_ITEM = "response_item"
private const val COMPACTED = "compacted"

class SqliteSession(
    override val agentId: String,
    private val database: Database,
) : Session {
    private suspend fun <T> inTransaction(block: () -> T): T = withContext(Dispatchers.IO) {
        transaction(database) { block() }
    }

    //region 追加

    override suspend fun append(items: List<ModelItem>): List<SessionRecord> =
        if (items.isEmpty()) emptyList() else inTransaction { insert(items) }

    /** 来源在同一个事务里读取事件、保存接收进度并返回要追加的条目。 */
    internal suspend fun appendObservation(
        source: Database,
        collect: (lastCompactionId: Long?) -> List<ModelItem>,
    ) {
        require(source === database) { "Observation and Session must share the same database" }
        inTransaction {
            val latest = Entries.select(Entries.id).where { Entries.agentId eq agentId }
                .andWhere { Entries.type eq COMPACTED }
                .orderBy(Entries.id to SortOrder.DESC).limit(1).singleOrNull()?.get(Entries.id)
            insert(collect(latest))
        }
    }

    override suspend fun compact(through: Long, replacement: List<ModelItem>): SessionRecord = inTransaction {
        val entry = Compaction(through, replacement)
        val previous = latestCompaction()
        entry.validate(previous, read(previous?.through ?: 0L, through, onlyModelItems = true))
        insert(listOf(entry)).single()
    }

    private fun insert(entries: List<SessionEntry>): List<SessionRecord> = entries.map { entry ->
        val id = Entries.insert { row ->
            row[Entries.agentId] = this@SqliteSession.agentId
            when (entry) {
                is ModelItem -> {
                    row[Entries.sourceModel] = entry.sourceModel
                    row[Entries.type] = MODEL_ITEM
                    row[Entries.payload] = entry.raw
                }
                is Compaction -> {
                    row[Entries.type] = COMPACTED
                    row[Entries.payload] = buildJsonObject {
                        put("through", entry.through)
                        put("replacement", JsonArray(entry.replacement.map { LlmJson.parseToJsonElement(it.raw) }))
                    }.toString()
                }
            }
        }[Entries.id]
        SessionRecord(id, entry)
    }

    //endregion

    //region 历史与有效上下文

    override suspend fun history(after: Long, through: Long) = inTransaction {
        read(after, through, onlyModelItems = false)
    }

    override suspend fun context(modelName: String) = inTransaction {
        val latest = latestCompaction()
        SessionContext(latest, read(latest?.through ?: 0L, Long.MAX_VALUE, onlyModelItems = true), modelName)
    }

    private fun latestCompaction(): Compaction? = Entries.select(Entries.payload)
        .where { Entries.agentId eq agentId }
        .andWhere { Entries.type eq COMPACTED }
        .orderBy(Entries.id to SortOrder.DESC).limit(1)
        .singleOrNull()?.let { decodeCompaction(it[Entries.payload]) }

    private fun read(after: Long, through: Long, onlyModelItems: Boolean): List<SessionRecord> {
        val query = Entries.selectAll().where { Entries.agentId eq agentId }
            .andWhere { Entries.id greater after }
            .andWhere { Entries.id lessEq through }
        if (onlyModelItems) query.andWhere { Entries.type eq MODEL_ITEM }
        return query.orderBy(Entries.id to SortOrder.ASC).map { row ->
            SessionRecord(row[Entries.id], decode(row[Entries.type], row[Entries.payload], row[Entries.sourceModel]))
        }
    }

    private fun decode(type: String, payload: String, sourceModel: String?): SessionEntry = when (type) {
        MODEL_ITEM -> ModelItem.restore(payload, sourceModel)
        COMPACTED -> decodeCompaction(payload)
        else -> error("Unknown session entry type: $type")
    }

    private fun decodeCompaction(payload: String): Compaction {
        val data = LlmJson.parseToJsonElement(payload).jsonObject
        return Compaction(
            data.getValue("through").jsonPrimitive.long,
            data.getValue("replacement").jsonArray.map { ModelItem.fromJson(it.jsonObject) },
        )
    }

    //endregion
}
