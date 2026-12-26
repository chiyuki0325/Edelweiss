package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.TaskBasis
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** 后台任务表的 DB 访问层，负责任务落库、终态更新、崩溃恢复与按完成序号加载时间线。 */
class BackgroundTaskRepository(
    private val database: Database,
    private val sequences: SequenceRepository = SequenceRepository(database),
) {
    /** 任务升级为后台时插入一条 RUNNING 记录，返回数据库自增 ID。 */
    suspend fun insertRunning(
        agentId: String,
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis? = null,
    ): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            BackgroundTasksTable.insert {
                it[BackgroundTasksTable.agentId] = agentId
                it[completedSeq] = null
                it[BackgroundTasksTable.toolName] = toolName
                it[BackgroundTasksTable.originalMotivation] = originalMotivation
                it[BackgroundTasksTable.taskBasis] = taskBasis?.wireName
                it[BackgroundTasksTable.intention] = intention
                it[status] = BackgroundTaskStatus.RUNNING.name
                it[startedAtNs] = startedAt.toEpochNanos()
                it[completedAtNs] = null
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
    ): Long {
        require(status != BackgroundTaskStatus.RUNNING) { "Terminal status must not be RUNNING" }
        return withContext(Dispatchers.IO) {
            transaction(database) {
                // 完成通知在进入终态这一刻才进入时间线，序号与终态更新同事务提交。
                val seq = sequences.nextInTransaction()
                val updated = BackgroundTasksTable.update({ BackgroundTasksTable.id eq taskId }) {
                    it[completedSeq] = seq
                    it[BackgroundTasksTable.status] = status.name
                    it[completedAtNs] = completedAt.toEpochNanos()
                    it[BackgroundTasksTable.finalSummary] = finalSummary
                    it[BackgroundTasksTable.outputPath] = outputPath
                }
                check(updated == 1) { "Cannot finish missing background task: id=$taskId" }
                seq
            }
        }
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
                val seq = sequences.nextInTransaction()
                BackgroundTasksTable.update({ BackgroundTasksTable.id eq taskId }) {
                    it[status] = BackgroundTaskStatus.INTERRUPTED.name
                    it[completedSeq] = seq
                    it[completedAtNs] = completedAt.toEpochNanos()
                    it[finalSummary] = summary
                }
            }
            runningIds.size
        }
    }

    /**
     * 按完成序号升序加载指定压缩游标之后的已完成后台任务。
     *
     * 任务 ID 在启动时分配，完成顺序可以倒挂；完成通知在进入终态时领取自己的序号，
     * 时间线和游标都只看这个序号。
     */
    suspend fun loadCompletedAfter(
        agentId: String,
        after: Long = 0,
    ): List<BackgroundTaskRecord> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            BackgroundTasksTable.selectAll()
                .where { BackgroundTasksTable.agentId eq agentId }
                .andWhere { BackgroundTasksTable.status neq BackgroundTaskStatus.RUNNING.name }
                .andWhere { BackgroundTasksTable.completedSeq greater after }
                .orderBy(BackgroundTasksTable.completedSeq to SortOrder.ASC)
                .toList()
        }
        rows.map(::toRecord)
    }

    private fun toRecord(row: ResultRow): BackgroundTaskRecord = BackgroundTaskRecord(
        id = row[BackgroundTasksTable.id],
        seq = checkNotNull(row[BackgroundTasksTable.completedSeq]) {
            "Completed background task ${row[BackgroundTasksTable.id]} has no completed_seq"
        },
        agentId = row[BackgroundTasksTable.agentId],
        toolName = row[BackgroundTasksTable.toolName],
        taskBasis = TaskBasis.parse(row[BackgroundTasksTable.taskBasis]),
        originalMotivation = row[BackgroundTasksTable.originalMotivation],
        intention = row[BackgroundTasksTable.intention],
        status = BackgroundTaskStatus.valueOf(row[BackgroundTasksTable.status]),
        startedAt = instantFromEpochNanos(row[BackgroundTasksTable.startedAtNs]),
        completedAt = row[BackgroundTasksTable.completedAtNs]?.let(::instantFromEpochNanos),
        finalSummary = row[BackgroundTasksTable.finalSummary],
        outputPath = row[BackgroundTasksTable.outputPath],
    )
}
