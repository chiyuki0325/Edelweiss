package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.subagent.AgentMailboxStore
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.allocateChildId
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.AgentMessagesTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * agent 消息表的 DB 访问层。
 *
 * 在写入任务信的同一事务内检查重名并回填完整 ID。
 */
class AgentMessageRepository(
    private val database: Database,
    private val clock: Clock = Clock.System,
) : AgentMailboxStore {
    override suspend fun insert(
        from: String,
        to: String,
        type: AgentMessageType,
        content: String,
    ): AgentMessage = withContext(Dispatchers.IO) {
        val at = clock.now()
        transaction(database) {
            val atNs = at.toEpochNanos()
            val metadata = AgentMessagesTable.select(AgentMessagesTable.metadata)
                .where { AgentMessagesTable.toAgent eq from }
                .andWhere { AgentMessagesTable.fromAgent eq to }
                .andWhere { AgentMessagesTable.type eq AgentMessageType.TASK.wireName }
                .firstOrNull()?.get(AgentMessagesTable.metadata) ?: "{}"
            val id = AgentMessagesTable.insert {
                it[AgentMessagesTable.metadata] = metadata
                it[fromAgent] = from
                it[toAgent] = to
                it[AgentMessagesTable.type] = type.wireName
                it[AgentMessagesTable.content] = content
                it[AgentMessagesTable.atNs] = atNs
            }[AgentMessagesTable.id]
            AgentMessage(
                id = id,
                from = from,
                to = to,
                type = type,
                metadata = Json.parseToJsonElement(metadata).jsonObject,
                content = content,
                at = instantFromEpochNanos(atNs),
            )
        }
    }

    /** 写 task 行并返回这封任务信；占位与回填在同一事务里。 */
    override suspend fun insertTask(
        from: String,
        content: String,
        metadata: JsonObject,
        localId: String?,
    ): AgentMessage = withContext(Dispatchers.IO) {
        val at = clock.now()
        transaction(database) {
            val atNs = at.toEpochNanos()
            val rowId = AgentMessagesTable.insert {
                it[AgentMessagesTable.metadata] = metadata.toString()
                it[fromAgent] = from
                it[toAgent] = ""
                it[AgentMessagesTable.type] = AgentMessageType.TASK.wireName
                it[AgentMessagesTable.content] = content
                it[AgentMessagesTable.atNs] = atNs
            }[AgentMessagesTable.id]
            val childId = allocateChildId(from, localId, rowId) { target ->
                AgentMessagesTable.select(AgentMessagesTable.id)
                    .where { AgentMessagesTable.toAgent eq target }
                    .andWhere { AgentMessagesTable.type eq AgentMessageType.TASK.wireName }
                    .limit(1).any()
            }
            val updated = AgentMessagesTable.update({ AgentMessagesTable.id eq rowId }) {
                it[toAgent] = childId
            }
            check(updated == 1) { "Cannot backfill task message: id=$rowId" }
            AgentMessage(
                rowId, from, childId, AgentMessageType.TASK, content, instantFromEpochNanos(atNs),
                metadata = metadata,
            )
        }
    }

    override suspend fun load(
        agentId: String,
        after: Long,
    ): List<AgentMessage> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            AgentMessagesTable.selectAll()
                .where { AgentMessagesTable.toAgent eq agentId }
                .andWhere { AgentMessagesTable.id greater after }
                .orderBy(AgentMessagesTable.id to SortOrder.ASC)
                .toList()
        }
        rows.map(::toMessage)
    }

    /** 某个持有者名下的子代理 id：`from_agent = ownerId 且 type = task` 的那些 `to_agent`。 */
    override suspend fun childIds(ownerId: String): Set<String> = withContext(Dispatchers.IO) {
        transaction(database) {
            AgentMessagesTable.selectAll()
                .where { AgentMessagesTable.fromAgent eq ownerId }
                .andWhere { AgentMessagesTable.type eq AgentMessageType.TASK.wireName }
                .map { it[AgentMessagesTable.toAgent] }
                .toSet()
        }
    }

    private fun toMessage(row: ResultRow): AgentMessage = AgentMessage(
        id = row[AgentMessagesTable.id],
        metadata = Json.parseToJsonElement(row[AgentMessagesTable.metadata]).jsonObject,
        from = row[AgentMessagesTable.fromAgent],
        to = row[AgentMessagesTable.toAgent],
        type = AgentMessageType.fromWire(row[AgentMessagesTable.type]),
        content = row[AgentMessagesTable.content],
        at = instantFromEpochNanos(row[AgentMessagesTable.atNs]),
    )
}
