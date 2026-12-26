package ink.chyk.edelweiss.agent.background

import ink.chyk.edelweiss.agent.TaskBasis
import ink.chyk.edelweiss.agent.timeline.Sequencer
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant

/** 单个 agent 的后台任务登记和结算。 */
interface BackgroundTaskStore {
    val agentId: String

    /** 任务升级为后台时登记一条 RUNNING 记录，返回任务 ID。 */
    suspend fun recordStarted(
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis? = null,
    ): Long

    /** 任务进入终态时写盘或记账，返回完整记录。 */
    suspend fun recordFinished(
        taskId: Long,
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis? = null,
        status: BackgroundTaskStatus,
        completedAt: Instant,
        finalSummary: String,
        outputPath: String?,
    ): BackgroundTaskRecord
}

/** 临时 agent 只在管理器的时间线里保留完成记录，这里负责分配任务 ID 和完成序号。 */
class InMemoryBackgroundTaskStore(
    override val agentId: String,
    private val sequencer: Sequencer,
) : BackgroundTaskStore {
    // 同一 step 里 PARALLEL 组的工具是并发跑的，
    // 两个长时工具（如 bash 与将来的 web_fetch）可能同时升级，所以发号必须是原子的
    private val nextTaskId = AtomicLong(0L)

    override suspend fun recordStarted(
        toolName: String,
        originalMotivation: String?,
        intention: String?,
        startedAt: Instant,
        taskBasis: TaskBasis?,
    ): Long = nextTaskId.incrementAndGet()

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
    ): BackgroundTaskRecord = BackgroundTaskRecord(
        id = taskId,
        seq = sequencer.next(),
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
