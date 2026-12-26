package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.TaskBasis
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.background.BackgroundTaskStore
import kotlin.time.Instant

/**
 * 持久化到数据库的后台任务存储。任务 ID 由数据库自增分配，完成通知的序号由全局时钟发放。
 */
class PersistentBackgroundTaskStore(
    override val agentId: String,
    private val repository: BackgroundTaskRepository,
) : BackgroundTaskStore {
    override suspend fun recordStarted(
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis?,
    ): Long = repository.insertRunning(
        agentId = agentId,
        toolName = toolName,
        originalMotivation = originalMotivation,
        taskBasis = taskBasis,
        intention = intention,
        startedAt = startedAt,
    )

    override suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis?,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord {
        val seq = repository.markFinished(
            taskId = taskId,
            status = status,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
        return BackgroundTaskRecord(
            id = taskId,
            seq = seq,
            agentId = agentId,
            toolName = toolName,
            originalMotivation = originalMotivation,
            taskBasis = taskBasis,
            intention = intention,
            status = status,
            startedAt = startedAt,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
    }

    suspend fun loadCompleted(after: Long) = repository.loadCompletedAfter(agentId, after)
}
