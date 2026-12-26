package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.llm.LlmOutputContent
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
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
                it[stepStartedAtNs] = step.stepStartedAt.toEpochNanos()
                it[committedAtNs] = step.committedAt?.toEpochNanos()
                it[status] = step.status.name
                it[entries] = json.encodeToString(entriesSerializer, step.entries)
                it[text] = step.entries.searchableText()
                it[inputTokens] = step.inputTokens
                it[outputTokens] = step.outputTokens
                it[modelName] = step.modelName
                it[ext] = step.ext?.toString()
            }[AgentStepsTable.id]
        }
    }

    /** 补全工具结果并把 step 标成 COMPLETED。 */
    suspend fun complete(step: AgentStep) {
        withContext(Dispatchers.IO) {
            val updated = transaction(database) {
                AgentStepsTable.update({ AgentStepsTable.id eq step.id }) {
                    it[committedAtNs] = step.committedAt?.toEpochNanos()
                    it[status] = step.status.name
                    it[ext] = step.ext?.toString()
                    it[entries] = json.encodeToString(entriesSerializer, step.entries)
                    it[text] = step.entries.searchableText()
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
                    it[committedAtNs] = committedAt.toEpochNanos()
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
    ): List<AgentStep> = query(agentId, after = after)

    suspend fun latest(agentId: String, before: Long?, limit: Int): List<AgentStep> =
        query(agentId, before = before, limit = limit, order = SortOrder.DESC)

    private suspend fun query(
        agentId: String,
        after: Long? = null,
        before: Long? = null,
        limit: Int? = null,
        order: SortOrder = SortOrder.ASC,
    ): List<AgentStep> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            val query = AgentStepsTable.selectAll()
                .where { AgentStepsTable.agentId eq agentId }
                .orderBy(AgentStepsTable.seq to order)
            if (after != null) query.andWhere { AgentStepsTable.seq greater after }
            if (before != null) query.andWhere { AgentStepsTable.seq less before }
            if (limit != null) query.limit(limit)
            query.toList()
        }
        rows.map { row ->
            AgentStep(
                id = row[AgentStepsTable.id],
                seq = row[AgentStepsTable.seq],
                agentId = row[AgentStepsTable.agentId],
                stepStartedAt = instantFromEpochNanos(row[AgentStepsTable.stepStartedAtNs]),
                committedAt = row[AgentStepsTable.committedAtNs]?.let(::instantFromEpochNanos),
                status = StepStatus.valueOf(row[AgentStepsTable.status]),
                entries = json.decodeFromString(entriesSerializer, row[AgentStepsTable.entries]),
                inputTokens = row[AgentStepsTable.inputTokens],
                outputTokens = row[AgentStepsTable.outputTokens],
                modelName = row[AgentStepsTable.modelName],
                ext = row[AgentStepsTable.ext]?.let { json.parseToJsonElement(it).jsonObject },
            )
        }
    }
}

/** 提取本次 step 里 assistant 普通文本的拼接结果，工具参数、结果与 reasoning 不进入该列。 */
internal fun List<StepEntry>.searchableText(): String? =
    asSequence()
        .filterIsInstance<StepEntry.Assistant>()
        .flatMap { it.content.asSequence() }
        .filterIsInstance<LlmOutputContent.Text>()
        .map { it.text }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
        .takeIf { it.isNotEmpty() }
