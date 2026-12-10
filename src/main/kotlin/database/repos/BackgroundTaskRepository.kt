package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.agent.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.BackgroundTaskStatus
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/** 后台任务表的 DB 访问层，负责任务落库、终态更新、崩溃恢复与按压缩游标加载完成时间线。 */
class BackgroundTaskRepository(
    private val database: Database,
) {
    /** 任务升级为后台时插入一条 RUNNING 记录，返回数据库自增 ID。 */
    suspend fun insertRunning(
        agentId: String,
        toolName: String,
        intention: String?,
        startedAt: Instant,
    ): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            BackgroundTasksTable.insert {
                it[BackgroundTasksTable.agentId] = agentId
                it[BackgroundTasksTable.toolName] = toolName
                it[BackgroundTasksTable.intention] = intention
                it[status] = BackgroundTaskStatus.RUNNING.name
                it[startedAtMs] = startedAt.toEpochMilliseconds()
                it[completedAtMs] = null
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
    ) {
        require(status != BackgroundTaskStatus.RUNNING) { "Terminal status must not be RUNNING" }
        withContext(Dispatchers.IO) {
            val updated = transaction(database) {
                BackgroundTasksTable.update({ BackgroundTasksTable.id eq taskId }) {
                    it[BackgroundTasksTable.status] = status.name
                    it[completedAtMs] = completedAt.toEpochMilliseconds()
                    it[BackgroundTasksTable.finalSummary] = finalSummary
                    it[BackgroundTasksTable.outputPath] = outputPath
                }
            }
            check(updated == 1) { "Cannot finish missing background task: id=$taskId" }
        }
    }

    /** 启动恢复时将上次进程遗留的 RUNNING 任务统一标记为 INTERRUPTED，返回更新行数。 */
    suspend fun markRunningAsInterrupted(
        completedAt: Instant,
        summary: String,
    ): Int = withContext(Dispatchers.IO) {
        transaction(database) {
            BackgroundTasksTable.update({ BackgroundTasksTable.status eq BackgroundTaskStatus.RUNNING.name }) {
                it[status] = BackgroundTaskStatus.INTERRUPTED.name
                it[completedAtMs] = completedAt.toEpochMilliseconds()
                it[finalSummary] = summary
            }
        }
    }

    /**
     * 按 `(completedAt, id)` 升序加载指定压缩游标之后的已完成后台任务。
     *
     * 任务 ID 在启动时分配，但完成顺序可以倒挂（如任务 1 跑得比任务 2 久），
     * 因此必须按 `(completed_at_ms, id)` 复合游标过滤，避免先启动、后完成的任务被漏掉。
     */
    suspend fun loadCompletedAfter(
        agentId: String,
        afterCompletedAt: Instant? = null,
        afterTaskId: Long = 0L,
    ): List<BackgroundTaskRecord> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            val query = BackgroundTasksTable.selectAll()
                .where { BackgroundTasksTable.agentId eq agentId }
                .andWhere { BackgroundTasksTable.status neq BackgroundTaskStatus.RUNNING.name }
            if (afterCompletedAt != null) {
                val cutoffMs = afterCompletedAt.toEpochMilliseconds()
                query.andWhere {
                    (BackgroundTasksTable.completedAtMs greater cutoffMs) or
                        ((BackgroundTasksTable.completedAtMs eq cutoffMs) and (BackgroundTasksTable.id greater afterTaskId))
                }
            }
            query.orderBy(
                BackgroundTasksTable.completedAtMs to SortOrder.ASC,
                BackgroundTasksTable.id to SortOrder.ASC,
            ).toList()
        }
        rows.map(::toRecord)
    }

    private fun toRecord(row: ResultRow): BackgroundTaskRecord = BackgroundTaskRecord(
        id = row[BackgroundTasksTable.id],
        agentId = row[BackgroundTasksTable.agentId],
        toolName = row[BackgroundTasksTable.toolName],
        intention = row[BackgroundTasksTable.intention],
        status = BackgroundTaskStatus.valueOf(row[BackgroundTasksTable.status]),
        startedAt = Instant.fromEpochMilliseconds(row[BackgroundTasksTable.startedAtMs]),
        completedAt = row[BackgroundTasksTable.completedAtMs]?.let(Instant::fromEpochMilliseconds),
        finalSummary = row[BackgroundTasksTable.finalSummary],
        outputPath = row[BackgroundTasksTable.outputPath],
    )
}
