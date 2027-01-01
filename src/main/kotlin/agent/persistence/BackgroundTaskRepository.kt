package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.BackgroundTaskCompletionsTable as Completions
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** 后台任务表的 DB 访问层，负责任务落库、终态更新、崩溃恢复与终态查询。 */
class BackgroundTaskRepository(
    private val database: Database,
) {
    /** 任务升级为后台时插入一条 RUNNING 记录，返回数据库自增 ID。 */
    suspend fun insertRunning(
        agentId: String,
        toolName: String,
        startedAt: Instant,
        metadata: JsonObject = EMPTY_METADATA,
    ): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            BackgroundTasksTable.insert {
                it[BackgroundTasksTable.agentId] = agentId
                it[BackgroundTasksTable.toolName] = toolName
                it[BackgroundTasksTable.metadata] = metadata.toString()
                it[status] = BackgroundTaskStatus.RUNNING.name
                it[startedAtNs] = startedAt.toEpochNanos()
                it[finalSummary] = null
                it[outputPath] = null
            }[BackgroundTasksTable.id]
        }
    }

    /** 将后台任务更新为终态（COMPLETED / KILLED / INTERRUPTED）并记录完成摘要与输出文件路径。 */
    suspend fun markFinished(
        taskId: Long,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): Long = withContext(Dispatchers.IO) {
        require(status != BackgroundTaskStatus.RUNNING) { "Terminal status must not be RUNNING" }
        transaction(database) { finish(taskId, status, completedAt, finalSummary, outputPath) }
    }

    private fun finish(
        taskId: Long,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        summary: String,
        path: String?,
    ): Long {
        val updated = BackgroundTasksTable.update({
            (BackgroundTasksTable.id eq taskId) and (BackgroundTasksTable.status eq BackgroundTaskStatus.RUNNING.name)
        }) {
            it[BackgroundTasksTable.status] = status.name
            it[finalSummary] = summary
            it[outputPath] = path
        }
        check(updated == 1) { "Cannot finish missing or settled background task: id=$taskId" }
        return Completions.insert {
            it[Completions.taskId] = taskId
            it[atNs] = completedAt.toEpochNanos()
        }[Completions.id]
    }

    /** 启动恢复时将上次进程遗留的 RUNNING 任务统一标记为 INTERRUPTED，返回更新行数。 */
    suspend fun markRunningAsInterrupted(
        completedAt: Instant,
        summary: String,
    ): Int = withContext(Dispatchers.IO) {
        transaction(database) {
            val runningIds = BackgroundTasksTable.selectAll()
                .where { BackgroundTasksTable.status eq BackgroundTaskStatus.RUNNING.name }
                .orderBy(BackgroundTasksTable.id to SortOrder.ASC)
                .map { it[BackgroundTasksTable.id] }
            for (taskId in runningIds) {
                finish(taskId, BackgroundTaskStatus.INTERRUPTED, completedAt, summary, null)
            }
            runningIds.size
        }
    }

    suspend fun loadCompleted(agentId: String, after: Long = 0L): List<BackgroundTaskRecord> =
        withContext(Dispatchers.IO) {
            transaction(database) {
                (Completions innerJoin BackgroundTasksTable).selectAll()
                    .where { BackgroundTasksTable.agentId eq agentId }
                    .andWhere { Completions.id greater after }
                    .orderBy(Completions.id to SortOrder.ASC)
                    .map(::toRecord)
            }
        }

    private fun toRecord(row: ResultRow): BackgroundTaskRecord = BackgroundTaskRecord(
        id = row[BackgroundTasksTable.id],
        agentId = row[BackgroundTasksTable.agentId],
        toolName = row[BackgroundTasksTable.toolName],
        metadata = Json.parseToJsonElement(row[BackgroundTasksTable.metadata]).jsonObject,
        status = BackgroundTaskStatus.valueOf(row[BackgroundTasksTable.status]),
        startedAt = instantFromEpochNanos(row[BackgroundTasksTable.startedAtNs]),
        completionId = row[Completions.id],
        completedAt = instantFromEpochNanos(row[Completions.atNs]),
        finalSummary = row[BackgroundTasksTable.finalSummary],
        outputPath = row[BackgroundTasksTable.outputPath],
    )
}
