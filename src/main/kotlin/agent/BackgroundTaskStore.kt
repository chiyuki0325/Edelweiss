package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.BackgroundTaskRepository
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 单个 agent 后台任务的记录与压缩游标存储。
 *
 * 长期 agent 使用 [PersistentBackgroundTaskStore] 持久化到数据库；
 * `persistJournal = false` 的临时 agent 使用 [InMemoryBackgroundTaskStore] 仅保存在内存中。
 */
interface BackgroundTaskStore {
    val agentId: String

    /** 任务升级为后台时登记一条 RUNNING 记录，返回任务 ID。 */
    suspend fun recordStarted(
        toolName: String,
        intention: String?,
        startedAt: Instant,
    ): Long

    /** 任务进入终态时写盘或记账，返回完整记录。 */
    suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        intention: String?,
        startedAt: Instant,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord

    /** 返回当前压缩游标之后的已完成任务时间线，按 `(completedAt, id)` 升序。 */
    suspend fun completedTimeline(): List<BackgroundTaskRecord>

    /** 压缩检查点落盘后推进复合游标 `(completedAt, id)`，语义与 [StepJournal.advanceCursor] 一致，单调向前。 */
    suspend fun advanceCursor(cutoffCompletedAt: Instant?, cutoffTaskId: Long)
}

/**
 * 持久化到数据库的后台任务存储，由数据库自增发号。
 */
class PersistentBackgroundTaskStore(
    override val agentId: String,
    private val repository: BackgroundTaskRepository,
) : BackgroundTaskStore {
    private val cursorMutex = Mutex()
    private var cursorCompletedAt: Instant? = null
    private var cursorTaskId: Long = 0L

    override suspend fun recordStarted(
        toolName: String,
        intention: String?,
        startedAt: Instant,
    ): Long = repository.insertRunning(
        agentId = agentId,
        toolName = toolName,
        intention = intention,
        startedAt = startedAt,
    )

    override suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        intention: String?,
        startedAt: Instant,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord {
        repository.markFinished(
            taskId = taskId,
            status = status,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
        return BackgroundTaskRecord(
            id = taskId,
            agentId = agentId,
            toolName = toolName,
            intention = intention,
            status = status,
            startedAt = startedAt,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
    }

    override suspend fun completedTimeline(): List<BackgroundTaskRecord> = cursorMutex.withLock {
        repository.loadCompletedAfter(agentId, cursorCompletedAt, cursorTaskId)
    }

    override suspend fun advanceCursor(cutoffCompletedAt: Instant?, cutoffTaskId: Long) {
        if (cutoffCompletedAt == null) return
        cursorMutex.withLock {
            if (!isAfterCursor(cutoffCompletedAt, cutoffTaskId, cursorCompletedAt, cursorTaskId)) return@withLock
            cursorCompletedAt = cutoffCompletedAt
            cursorTaskId = cutoffTaskId
        }
    }
}

/**
 * 纯内存的后台任务存储，不落盘，任务 ID 从 1 开始且只活到本 agent 关闭。
 */
class InMemoryBackgroundTaskStore(
    override val agentId: String,
) : BackgroundTaskStore {
    // 同一 step 里 READONLY 泳道的工具是并发跑的，
    // 两个长时工具（如 bash 与将来的 web_fetch）可能同时升级，所以发号必须是原子的
    private val nextTaskId = AtomicLong(0L)
    private val mutex = Mutex()
    private val completed = ArrayList<BackgroundTaskRecord>()
    private var cursorCompletedAt: Instant? = null
    private var cursorTaskId: Long = 0L

    override suspend fun recordStarted(
        toolName: String,
        intention: String?,
        startedAt: Instant,
    ): Long = nextTaskId.incrementAndGet()

    override suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        intention: String?,
        startedAt: Instant,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord {
        val record = BackgroundTaskRecord(
            id = taskId,
            agentId = agentId,
            toolName = toolName,
            intention = intention,
            status = status,
            startedAt = startedAt,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
        mutex.withLock { completed += record }
        return record
    }

    override suspend fun completedTimeline(): List<BackgroundTaskRecord> = mutex.withLock {
        completed
            .filter { isAfterCursor(it.at, it.id, cursorCompletedAt, cursorTaskId) }
            .sortedWith(COMPLETED_ORDER)
    }

    override suspend fun advanceCursor(cutoffCompletedAt: Instant?, cutoffTaskId: Long) {
        if (cutoffCompletedAt == null) return
        mutex.withLock {
            if (!isAfterCursor(cutoffCompletedAt, cutoffTaskId, cursorCompletedAt, cursorTaskId)) return@withLock
            cursorCompletedAt = cutoffCompletedAt
            cursorTaskId = cutoffTaskId
            // 纯内存模式没有数据库兜底，推进游标时顺手丢掉不会再被读到的记录
            completed.removeAll { !isAfterCursor(it.at, it.id, cursorCompletedAt, cursorTaskId) }
        }
    }
}

/** 与 `BackgroundTaskRepository.loadCompletedAfter` 的 `(completed_at_ms, id)` 排序保持一致。 */
private val COMPLETED_ORDER: Comparator<BackgroundTaskRecord> =
    compareBy<BackgroundTaskRecord> { it.at }.thenBy { it.id }

private fun isAfterCursor(
    completedAt: Instant,
    taskId: Long,
    afterCompletedAt: Instant?,
    afterTaskId: Long,
): Boolean = when {
    afterCompletedAt == null -> true
    completedAt > afterCompletedAt -> true
    completedAt == afterCompletedAt && taskId > afterTaskId -> true
    else -> false
}
