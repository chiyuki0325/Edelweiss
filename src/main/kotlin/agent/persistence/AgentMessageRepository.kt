package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.subagent.AgentMailboxStore
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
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
 * 写入时在同一事务里从全局时钟领取序号；[insertTask] 先插占位行拿到主键，
 * 再把 `to_agent` 回填为 `sa-{主键}`，外面读不到占位值。
 */
class AgentMessageRepository(
    private val database: Database,
    private val sequences: SequenceRepository = SequenceRepository(database),
    private val clock: Clock = Clock.System,
) : AgentMailboxStore {
    /** 写一条消息并返回；`seq` 与写入同事务提交。 */
    override suspend fun insert(
        from: String,
        to: String,
        type: AgentMessageType,
        content: String,
    ): AgentMessage = withContext(Dispatchers.IO) {
        val at = clock.now()
        transaction(database) {
            val seq = sequences.nextInTransaction()
            val atNs = at.toEpochNanos()
            val metadata = AgentMessagesTable.select(AgentMessagesTable.metadata)
                .where { AgentMessagesTable.toAgent eq from }
                .andWhere { AgentMessagesTable.fromAgent eq to }
                .andWhere { AgentMessagesTable.type eq AgentMessageType.TASK.wireName }
                .firstOrNull()?.get(AgentMessagesTable.metadata) ?: "{}"
            val id = AgentMessagesTable.insert {
                it[AgentMessagesTable.metadata] = metadata
                it[AgentMessagesTable.seq] = seq
                it[fromAgent] = from
                it[toAgent] = to
                it[AgentMessagesTable.type] = type.wireName
                it[AgentMessagesTable.content] = content
                it[AgentMessagesTable.atNs] = atNs
            }[AgentMessagesTable.id]
            AgentMessage(
                id = id,
                seq = seq,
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
    ): AgentMessage = withContext(Dispatchers.IO) {
        val at = clock.now()
        transaction(database) {
            val seq = sequences.nextInTransaction()
            val atNs = at.toEpochNanos()
            val rowId = AgentMessagesTable.insert {
                it[AgentMessagesTable.metadata] = metadata.toString()
                it[AgentMessagesTable.seq] = seq
                it[fromAgent] = from
                it[toAgent] = ""
                it[AgentMessagesTable.type] = AgentMessageType.TASK.wireName
                it[AgentMessagesTable.content] = content
                it[AgentMessagesTable.atNs] = atNs
            }[AgentMessagesTable.id]
            val childId = "sa-$rowId"
            val updated = AgentMessagesTable.update({ AgentMessagesTable.id eq rowId }) {
                it[toAgent] = childId
            }
            check(updated == 1) { "Cannot backfill task message: id=$rowId" }
            AgentMessage(
                rowId, seq, from, childId, AgentMessageType.TASK, content, instantFromEpochNanos(atNs),
                metadata = metadata,
            )
        }
    }

    /** 读某个 agent 的收件箱里 `seq` 大于 [after] 的消息，按 `seq` 升序。 */
    override suspend fun load(
        agentId: String,
        after: Long,
    ): List<AgentMessage> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            AgentMessagesTable.selectAll()
                .where { AgentMessagesTable.toAgent eq agentId }
                .andWhere { AgentMessagesTable.seq greater after }
                .orderBy(AgentMessagesTable.seq to SortOrder.ASC)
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
        seq = row[AgentMessagesTable.seq],
        from = row[AgentMessagesTable.fromAgent],
        to = row[AgentMessagesTable.toAgent],
        type = AgentMessageType.fromWire(row[AgentMessagesTable.type]),
        content = row[AgentMessagesTable.content],
        at = instantFromEpochNanos(row[AgentMessagesTable.atNs]),
    )
}
