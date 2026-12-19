package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.BackgroundTaskRepository
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 单个 agent 后台任务的持久化和恢复。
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

    /** 返回指定切点之后的已完成任务时间线，按完成序号升序。 */
    suspend fun loadCompleted(after: Long): List<BackgroundTaskRecord>
}

/**
 * 持久化到数据库的后台任务存储。任务 ID 由数据库自增分配，完成通知的序号由全局时钟发放。
 */
class PersistentBackgroundTaskStore(
    override val agentId: String,
    private val repository: BackgroundTaskRepository,
) : BackgroundTaskStore {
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
            intention = intention,
            status = status,
            startedAt = startedAt,
            completedAt = completedAt,
            finalSummary = finalSummary,
            outputPath = outputPath,
        )
    }

    override suspend fun loadCompleted(after: Long) = repository.loadCompletedAfter(agentId, after)
}

/**
 * 纯内存的后台任务存储，不落盘，任务 ID 从 1 开始且只活到本 agent 关闭。
 */
class InMemoryBackgroundTaskStore(
    override val agentId: String,
    private val sequencer: Sequencer,
) : BackgroundTaskStore {
    // 同一 step 里 PARALLEL 组的工具是并发跑的，
    // 两个长时工具（如 bash 与将来的 web_fetch）可能同时升级，所以发号必须是原子的
    private val nextTaskId = AtomicLong(0L)
    private val mutex = Mutex()
    private val completed = ArrayList<BackgroundTaskRecord>()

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
        return mutex.withLock {
            val record = BackgroundTaskRecord(
                id = taskId,
                seq = sequencer.next(),
                agentId = agentId,
                toolName = toolName,
                intention = intention,
                status = status,
                startedAt = startedAt,
                completedAt = completedAt,
                finalSummary = finalSummary,
                outputPath = outputPath,
            )
            completed += record
            record
        }
    }

    override suspend fun loadCompleted(after: Long) = mutex.withLock {
        completed.filter { it.seq > after }
    }
}
