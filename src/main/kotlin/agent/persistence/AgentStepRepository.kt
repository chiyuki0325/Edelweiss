package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * agent step journal 的 DB 访问层。
 *
 * 只负责单行读写，不缓存、不决定可见性。StepJournal 负责“先写盘、再写内存”的顺序，
 * 以及哪些状态参与上下文组装。
 */
class AgentStepRepository(
    private val database: Database,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val entriesSerializer = ListSerializer(StepEntry.serializer())

    /** 插入 PENDING step，返回数据库自增 ID。 */
    suspend fun insertPending(step: AgentStep): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            AgentStepsTable.insert {
                it[seq] = step.seq
                it[agentId] = step.agentId
                it[stepStartedAtMs] = step.stepStartedAt.toEpochMilliseconds()
                it[committedAtMs] = step.committedAt?.toEpochMilliseconds()
                it[status] = step.status.name
                it[entries] = json.encodeToString(entriesSerializer, step.entries)
                it[inputTokens] = step.inputTokens
                it[outputTokens] = step.outputTokens
                it[modelName] = step.modelName
            }[AgentStepsTable.id]
        }
    }

    /** 补全工具结果并把 step 标成 COMPLETED。 */
    suspend fun complete(step: AgentStep) {
        withContext(Dispatchers.IO) {
            val updated = transaction(database) {
                AgentStepsTable.update({ AgentStepsTable.id eq step.id }) {
                    it[committedAtMs] = step.committedAt?.toEpochMilliseconds()
                    it[status] = step.status.name
                    it[entries] = json.encodeToString(entriesSerializer, step.entries)
                }
            }
            check(updated == 1) { "Cannot complete missing agent step: id=${step.id}" }
        }
    }

    /** 把 step 标成 ABORTED；entries 保留中断时已有的内容。 */
    suspend fun abort(stepId: Long, committedAt: Instant) {
        withContext(Dispatchers.IO) {
            val updated = transaction(database) {
                AgentStepsTable.update({ AgentStepsTable.id eq stepId }) {
                    it[committedAtMs] = committedAt.toEpochMilliseconds()
                    it[status] = StepStatus.ABORTED.name
                }
            }
            check(updated == 1) { "Cannot abort missing agent step: id=$stepId" }
        }
    }

    /** 按 `seq` 升序加载 [after] 之后的 step。 */
    suspend fun load(
        agentId: String,
        after: Long = 0,
    ): List<AgentStep> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            AgentStepsTable.selectAll()
                .where { AgentStepsTable.agentId eq agentId }
                .andWhere { AgentStepsTable.seq greater after }
                .orderBy(AgentStepsTable.seq to SortOrder.ASC)
                .toList()
        }
        rows.map { row ->
            AgentStep(
                id = row[AgentStepsTable.id],
                seq = row[AgentStepsTable.seq],
                agentId = row[AgentStepsTable.agentId],
                stepStartedAt = Instant.fromEpochMilliseconds(row[AgentStepsTable.stepStartedAtMs]),
                committedAt = row[AgentStepsTable.committedAtMs]?.let(Instant::fromEpochMilliseconds),
                status = StepStatus.valueOf(row[AgentStepsTable.status]),
                entries = json.decodeFromString(entriesSerializer, row[AgentStepsTable.entries]),
                inputTokens = row[AgentStepsTable.inputTokens],
                outputTokens = row[AgentStepsTable.outputTokens],
                modelName = row[AgentStepsTable.modelName],
            )
        }
    }
}
