package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.background.BackgroundTaskStore
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject

/**
 * 持久化到数据库的后台任务存储。任务 ID 由数据库自增分配，完成事件有自己的自增主键。
 */
class PersistentBackgroundTaskStore(
    override val agentId: String,
    private val repository: BackgroundTaskRepository,
) : BackgroundTaskStore {
    override suspend fun completedAfter(after: Long) = repository.loadCompleted(agentId, after)

    override suspend fun recordStarted(
        toolName: String,
        startedAt: Instant,
        metadata: JsonObject,
    ): Long = repository.insertRunning(
        agentId = agentId,
        toolName = toolName,
        metadata = metadata,
        startedAt = startedAt,
    )

    override suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        startedAt: Instant,
        metadata: JsonObject,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord {
        val completionId = repository.markFinished(
            taskId = taskId,
            status = status,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
        return BackgroundTaskRecord(
            id = taskId,
            completionId = completionId,
            agentId = agentId,
            toolName = toolName,
            metadata = metadata,
            status = status,
            startedAt = startedAt,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
    }
}
