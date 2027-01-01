package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.ObservationContext
import ink.chyk.edelweiss.agent.session.COMPACTED
import ink.chyk.edelweiss.agent.session.RESPONSE_ITEM
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionContext
import ink.chyk.edelweiss.agent.session.SessionEntry
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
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
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

internal fun Entries.excludingReasoning() = (type neq RESPONSE_ITEM) or (itemType neq "reasoning")

internal fun Compaction.toPayload() = buildJsonObject {
    put("through", through)
    put("replacement", JsonArray(replacement.map { item ->
        buildJsonObject {
            put("item_type", item.type)
            put("payload", LlmJson.parseToJsonElement(item.raw))
        }
    }))
}

class SqliteSession(
    override val agentId: String,
    private val database: Database,
) : Session {
    internal val exports = SessionExports(agentId, database)

    private suspend fun <T> inTransaction(block: () -> T): T = withContext(Dispatchers.IO) {
        transaction(database) { block() }
    }

    //region 追加

    override suspend fun append(items: List<Item>): List<SessionRecord> =
        if (items.isEmpty()) emptyList() else inTransaction { insert(items) }

    /** 来源在同一个事务里读取事件、保存接收进度并返回要追加的条目。 */
    override suspend fun appendObservation(collect: suspend (ObservationContext) -> List<Item>) =
        withContext(Dispatchers.IO) {
            val context = suspendTransaction(db = database) {
                val latest = Entries.select(Entries.id).where { Entries.agentId eq agentId }
                    .andWhere { Entries.type eq COMPACTED }
                    .orderBy(Entries.id to SortOrder.DESC).limit(1).singleOrNull()?.get(Entries.id)
                val scope = ObservationContext(agentId, latest, database)
                insert(collect(scope))
                scope
            }
            context.committed()
        }

    override suspend fun compact(through: Long, replacement: List<Item>): SessionRecord = inTransaction {
        val entry = Compaction(through, replacement)
        val previous = latestCompaction()
        entry.validate(previous, read(previous?.through ?: 0L, through, onlyItems = true))
        insert(listOf(entry)).single()
    }

    private fun insert(entries: List<SessionEntry>): List<SessionRecord> = entries.map { entry ->
        val id = Entries.insert { row ->
            row[Entries.agentId] = this@SqliteSession.agentId
            when (entry) {
                is Item -> {
                    row[Entries.sourceModel] = (entry as? ModelItem)?.sourceModel
                    row[Entries.type] = entry.type
                    row[Entries.itemType] = entry.itemType
                    row[Entries.payload] = entry.raw
                }
                is Compaction -> {
                    row[Entries.type] = COMPACTED
                    row[Entries.payload] = entry.toPayload().toString()
                }
            }
        }[Entries.id]
        SessionRecord(id, entry)
    }

    //endregion

    //region 历史与有效上下文

    override suspend fun history(after: Long, through: Long) = inTransaction {
        read(after, through, onlyItems = false)
    }

    override suspend fun latest(before: Long?, limit: Int) = inTransaction {
        val query = Entries.selectAll().where { Entries.agentId eq agentId }
        if (before != null) query.andWhere { Entries.id less before }
        query.orderBy(Entries.id to SortOrder.DESC).limit(limit).map { row ->
            SessionRecord(row[Entries.id], decode(row))
        }
    }

    override suspend fun context(modelName: String) = inTransaction {
        val latest = latestCompaction()
        val tail = read(latest?.through ?: 0L, Long.MAX_VALUE, onlyItems = true, modelName = modelName)
        SessionContext(latest, tail)
    }

    private fun latestCompaction(): Compaction? = Entries.select(Entries.payload)
        .where { Entries.agentId eq agentId }
        .andWhere { Entries.type eq COMPACTED }
        .orderBy(Entries.id to SortOrder.DESC).limit(1)
        .singleOrNull()?.let { decodeCompaction(it[Entries.payload]) }

    private fun read(after: Long, through: Long, onlyItems: Boolean, modelName: String? = null): List<SessionRecord> {
        val query = Entries.selectAll().where { Entries.agentId eq agentId }
            .andWhere { Entries.id greater after }
            .andWhere { Entries.id lessEq through }
        if (onlyItems) query.andWhere { Entries.type neq COMPACTED }
        if (modelName != null) query.andWhere {
            Entries.excludingReasoning() or Entries.sourceModel.isNull() or (Entries.sourceModel eq modelName)
        }
        return query.orderBy(Entries.id to SortOrder.ASC).map { row -> SessionRecord(row[Entries.id], decode(row)) }
    }

    private fun decode(row: ResultRow): SessionEntry {
        val raw = row[Entries.payload]
        return when (val type = row[Entries.type]) {
            RESPONSE_ITEM -> ModelItem.restore(raw, requireNotNull(row[Entries.itemType]), row[Entries.sourceModel])
            COMPACTED -> decodeCompaction(raw)
            else -> ApplicationItem(type, raw, row[Entries.itemType])
        }
    }

    private fun decodeCompaction(payload: String): Compaction {
        val data = LlmJson.parseToJsonElement(payload).jsonObject
        return Compaction(
            data.getValue("through").jsonPrimitive.long,
            data.getValue("replacement").jsonArray.map {
                val item = it.jsonObject
                when (val type = item["item_type"]?.jsonPrimitive?.content) {
                    null -> ModelItem.fromJson(item)
                    RESPONSE_ITEM -> ModelItem.fromJson(item.getValue("payload").jsonObject)
                    else -> ApplicationItem(type, item.getValue("payload"))
                }
            },
        )
    }

    //endregion
}
