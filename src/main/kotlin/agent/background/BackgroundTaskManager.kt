package ink.chyk.edelweiss.agent.background

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.agent.timeline.StepJournal
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolBackgroundPolicy
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.llm.LlmInputContent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * 归属单个 [Agent] 的后台任务管理器，与 [StepJournal] 平级，由一个 Agent 私有持有。
 *
 * 任意声明了 [ToolBackgroundPolicy.Enabled] 的工具都通过 [runOrBackground] 执行：
 * 先在独立作用域里跑满前台等待窗口，窗口内结束则直接返回结果、不落库；
 * 超时仍未结束时原地升级为受管后台任务，释放当前 step 让 agent 继续响应外部消息，
 * 任务结束后将结果落库并通过 [taskCompletions] 通知订阅者（通常是 `ChatSession` 唤醒调度器）。
 *
 * 因为只服务一个 agent，任务天然按 Agent 隔离：`kill_task` 杀不掉别的会话的任务，
 * 关闭本 Agent 也只回收它自己的进程树。配置了 `AgentSpec.backgroundThreshold` 的 Agent
 * 会由 [AgentRegistry] 自动装配 [killTaskTool]，模型因此总能终止自己启动的后台任务。
 *
 * 任务取消依赖 Kotlin 协程的结构化取消（`bash` 在 `finally` 杀进程树，HTTP 工具自动中断请求），
 * 因此管理器本身不耦合任何具体工具实现。
 */
class BackgroundTaskManager(
    private val store: BackgroundTaskStore,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val clock: Clock = Clock.System,
    private val owner: Agent? = null,
) : AutoCloseable {

    //region 内部状态与对外属性

    private class ManagedTask(
        val id: Long,
        val toolName: String,
        val intention: String?,
        val startedAt: Instant,
        val outputMaxBytes: Int,
        val job: Job,
        val progress: ToolTaskProgress,
        val killedByTool: AtomicBoolean = AtomicBoolean(false),
    )

    private data class ExecutionResult(
        val outcome: ToolOutcome,
        val failed: Boolean = false,
    )

    private val agentId: String get() = store.agentId
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val activeTasks = ConcurrentHashMap<Long, ManagedTask>()
    private val closed = AtomicBoolean(false)

    private val _taskCompletions = MutableSharedFlow<BackgroundTaskRecord>(extraBufferCapacity = 64)

    /** 本 Agent 后台任务进入终态时发出，供外层唤醒调度器。订阅者随自身作用域取消即可。 */
    val taskCompletions: SharedFlow<BackgroundTaskRecord> = _taskCompletions.asSharedFlow()

    /** 当前是否有后台任务在跑；[Agent.closeIfIdle] 据此拒绝淘汰仍有任务的 Agent。 */
    val hasActiveTasks: Boolean get() = activeTasks.isNotEmpty()

    //endregion

    //region 前台执行与后台升级

    /**
     * 先在前台等待 [foregroundWait]，窗口内完成则直接返回结果，超时未完则升级为后台任务继续执行。
     */
    suspend fun runOrBackground(
        toolName: String,
        intention: String?,
        foregroundWait: Duration,
        outputMaxBytes: Int,
        block: suspend () -> ToolOutcome,
    ): RunOrBackgroundResult {
        check(!closed.get()) { "BackgroundTaskManager is closed" }
        require(foregroundWait.isPositive()) { "foregroundWait must be positive" }

        val startedAt = clock.now()
        val progress = ToolTaskProgress()

        // 1. 工具协程只产出执行结果，不感知前台/后台切换，由本调用方单方决定归属
        val execution: Deferred<ExecutionResult> = scope.async(progress) {
            try {
                ExecutionResult(outcome = block(), failed = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Backgroundable tool execution failed: agentId={} tool={}", agentId, toolName, error)
                ExecutionResult(
                    outcome = ToolOutcome.error(
                        message = "Tool $toolName failed: ${error.message ?: error::class.simpleName}",
                        stillWorking = true,
                    ),
                    failed = true,
                )
            }
        }

        // 2. 等待前台窗口；窗口内完成或超时边界瞬间已完成则直接返回
        val quickResult = try {
            withTimeoutOrNull(foregroundWait) { execution.await() }
        } catch (error: CancellationException) {
            execution.cancel(error)
            throw error
        }

        if (quickResult != null) {
            return RunOrBackgroundResult.Completed(quickResult.outcome)
        }
        if (execution.isCompleted) {
            return RunOrBackgroundResult.Completed(execution.await().outcome)
        }

        // 3. 超时仍未完成：登记为受管后台任务
        val managed = try {
            if (closed.get()) throw CancellationException("BackgroundTaskManager is closed")
            val taskId = store.recordStarted(toolName, intention, startedAt)
            ManagedTask(
                id = taskId,
                toolName = toolName,
                intention = intention,
                startedAt = startedAt,
                outputMaxBytes = outputMaxBytes,
                job = execution,
                progress = progress,
            ).also { created ->
                activeTasks[taskId] = created
                // close() 可能在 recordStarted 期间清空了 activeTasks，发布后再复查一次防止残留
                if (closed.get()) {
                    activeTasks.remove(taskId)
                    throw CancellationException("BackgroundTaskManager is closed")
                }
                progress.markBackgrounded(taskId)
            }
        } catch (error: Throwable) {
            execution.cancel(CancellationException("Failed to promote task to background", error))
            throw error
        }

        // 4. 挂接独立收尾协程：即使工具在 recordStarted 期间已完成，await() 也会立刻拿到结果并按序落盘；
        //    killTask 只取消 execution，不会误取消这条收尾协程
        scope.launch {
            var result: ExecutionResult? = null
            var cancelled = false
            try {
                result = execution.await()
            } catch (error: CancellationException) {
                // 关机取消不写终态，由下次启动恢复统一将 RUNNING 标为 INTERRUPTED
                if (closed.get()) throw error
                cancelled = true
            } catch (error: Throwable) {
                logger.error(
                    "Unexpected error in background task: id={} agentId={} tool={}",
                    managed.id, agentId, toolName, error,
                )
                result = ExecutionResult(
                    outcome = ToolOutcome.error(
                        message = "Tool $toolName failed: ${error.message ?: error::class.simpleName}",
                        stillWorking = true,
                    ),
                    failed = true,
                )
            }

            val terminalStatus = when {
                managed.killedByTool.get() -> BackgroundTaskStatus.KILLED
                cancelled -> BackgroundTaskStatus.INTERRUPTED
                result?.failed == true -> BackgroundTaskStatus.FAILED
                else -> BackgroundTaskStatus.COMPLETED
            }
            finalizeBackgroundTask(managed, result?.outcome, terminalStatus)
        }

        logger.info(
            "Tool promoted to background task: id={} agentId={} tool={} intention={}",
            managed.id, agentId, toolName, intention,
        )
        return RunOrBackgroundResult.Backgrounded(
            taskId = managed.id,
            outputPath = runCatching { progress.currentOutputPath() }.getOrNull(),
            liveSummary = runCatching { progress.currentLiveSummary() }.getOrDefault(""),
        )
    }

    //endregion

    //region 后台任务收尾与终态落盘

    private suspend fun finalizeBackgroundTask(
        managed: ManagedTask,
        outcome: ToolOutcome?,
        status: BackgroundTaskStatus,
    ) {
        withContext(NonCancellable) {
            try {
                val outputPath = runCatching { managed.progress.currentOutputPath() }.getOrNull()
                val rawSummary = when (status) {
                    BackgroundTaskStatus.KILLED -> buildCancelledSummary(
                        prefix = "Killed by kill_task.",
                        liveSummary = runCatching { managed.progress.currentLiveSummary() }.getOrDefault(""),
                    )

                    BackgroundTaskStatus.INTERRUPTED -> buildCancelledSummary(
                        prefix = "Task interrupted.",
                        liveSummary = runCatching { managed.progress.currentLiveSummary() }.getOrDefault(""),
                    )

                    BackgroundTaskStatus.COMPLETED,
                    BackgroundTaskStatus.FAILED,
                    -> extractTextSummary(outcome)
                    BackgroundTaskStatus.RUNNING -> ""
                }
                val limitedSummary = outputLimiter.limitText(
                    toolName = "${managed.toolName}-task-${managed.id}",
                    content = rawSummary,
                    maxBytes = managed.outputMaxBytes,
                )
                val completedAt = clock.now()
                suspend fun finish() = store.recordFinished(
                    taskId = managed.id,
                    toolName = managed.toolName,
                    intention = managed.intention,
                    startedAt = managed.startedAt,
                    status = status,
                    completedAt = completedAt,
                    finalSummary = limitedSummary,
                    outputPath = outputPath,
                )
                val record = owner?.context?.withHistoryLock {
                    finish().also(timeline::append)
                } ?: finish()
                activeTasks.remove(managed.id)
                logger.info(
                    "Background task finished: id={} agentId={} tool={} status={}",
                    managed.id, agentId, managed.toolName, status,
                )
                // 订阅者可能正卡在唤醒调度器里，收尾协程又处在 NonCancellable 中，这里不能挂起
                if (!_taskCompletions.tryEmit(record)) {
                    logger.warn("Background task completion event dropped: agentId={} taskId={}", agentId, managed.id)
                }
            } catch (error: Throwable) {
                activeTasks.remove(managed.id)
                logger.error(
                    "Failed to finalize background task: id={} agentId={} tool={}",
                    managed.id, agentId, managed.toolName, error,
                )
            }
        }
    }

    private fun extractTextSummary(outcome: ToolOutcome?): String {
        if (outcome == null) return ""
        return outcome.content
            .filterIsInstance<LlmInputContent.Text>()
            .joinToString("\n") { it.text }
    }

    private fun buildCancelledSummary(prefix: String, liveSummary: String): String =
        if (liveSummary.isBlank()) prefix else "$prefix\n\n$liveSummary"

    //endregion

    //region 状态查询与时间线恢复

    /** 当前仍在运行的后台任务快照，供尾部提示词展示。 */
    fun activeTasks(): List<ActiveBackgroundTask> = activeTasks.values
        .sortedBy { it.id }
        .map { managed ->
            ActiveBackgroundTask(
                id = managed.id,
                toolName = managed.toolName,
                intention = managed.intention,
                startedAt = managed.startedAt,
                liveSummary = runCatching { managed.progress.currentLiveSummary() }.getOrDefault(""),
                outputPath = runCatching { managed.progress.currentOutputPath() }.getOrNull(),
            )
        }

    internal val timeline = RecordTimeline<BackgroundTaskRecord>()

    internal suspend fun restore(cutoff: Long) {
        timeline.restore(store.loadCompleted(cutoff))
    }

    suspend fun completedTimeline(): List<BackgroundTaskRecord> =
        owner?.context?.withHistoryLock { timeline.entries() } ?: store.loadCompleted(0)

    //endregion

    //region 任务终止与 kill_task 工具

    /** 终止本 Agent 的运行中后台任务；任务不存在或已结束时返回 [KillTaskResult.NotFound]。 */
    fun killTask(taskId: Long): KillTaskResult {
        val managed = activeTasks[taskId]
            ?: return KillTaskResult.NotFound("No running background task with id $taskId")
        if (managed.killedByTool.compareAndSet(false, true)) {
            logger.info("Killing background task: id={} agentId={} tool={}", taskId, agentId, managed.toolName)
            managed.job.cancel(CancellationException("Killed by kill_task"))
        }
        return KillTaskResult.Killed(taskId)
    }

    /**
     * 本 Agent 提供的 `kill_task` 工具。
     *
     * 只在启用后台任务时由 [AgentRegistry] 自动追加进工具列表，闭包直接操作本管理器，
     * 因此 `agent` 包不必反向依赖 `tools` 包。
     */
    val killTaskTool: AgentTool = typedTool<KillTaskArgs>(
        name = KILL_TASK_TOOL_NAME,
        description = "Kill a running background task by its task ID.",
        parameters = objectSchema {
            integer(
                name = "task_id",
                description = "The background task ID to kill.",
                required = true,
                minimum = 1,
            )
        },
        lane = ToolExecutionLane.SERIAL,
        recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
        validate = { args ->
            buildList {
                if (args.taskId <= 0L) add("task_id must be positive")
            }
        },
        execute = { args ->
            when (val result = killTask(args.taskId)) {
                is KillTaskResult.Killed -> ToolOutcome.json(
                    element = buildJsonObject {
                        put("ok", true)
                        put("task_id", result.taskId)
                    },
                    stillWorking = true,
                )

                is KillTaskResult.NotFound -> ToolOutcome.error(
                    message = result.message,
                    stillWorking = true,
                )
            }
        },
    )

    //endregion

    //region 关闭与回收

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeTasks.clear()
        scope.cancel(CancellationException("BackgroundTaskManager closed"))
        if (scopeJob.isCompleted) return

        // 等 scope 下所有子协程（含前台/后台工具的取消清理与进行中的收尾）排空再退出，避免留下孤儿进程
        val drained = runBlocking {
            withTimeoutOrNull(SHUTDOWN_WAIT_MS.milliseconds) {
                scopeJob.join()
                true
            } ?: false
        }
        if (!drained) {
            logger.warn("Timed out waiting {}ms for background task scope to drain during shutdown", SHUTDOWN_WAIT_MS)
        }
    }

    //endregion

    private companion object {
        const val SHUTDOWN_WAIT_MS = 3_000L
    }
}

//region 对外类型与常量

sealed interface RunOrBackgroundResult {
    /** 工具在前台等待窗口内执行完毕，直接走同步结果返回，不生成后台任务。 */
    data class Completed(val outcome: ToolOutcome) : RunOrBackgroundResult

    /** 工具超过前台等待阈值仍未结束，已无缝升级为后台任务继续运行。 */
    data class Backgrounded(
        val taskId: Long,
        val outputPath: String?,
        val liveSummary: String,
    ) : RunOrBackgroundResult
}

sealed interface KillTaskResult {
    data class Killed(val taskId: Long) : KillTaskResult
    data class NotFound(val message: String) : KillTaskResult
}

const val KILL_TASK_TOOL_NAME = "kill_task"

@Serializable
private data class KillTaskArgs(
    @SerialName("task_id")
    val taskId: Long,
)

//endregion
