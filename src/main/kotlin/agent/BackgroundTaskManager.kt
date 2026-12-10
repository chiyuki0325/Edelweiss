package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.BackgroundTaskRepository
import ink.chyk.edelweiss.llm.LlmInputContent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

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

/**
 * 基于协程的通用后台任务管理器。
 *
 * 任意声明了 [ToolBackgroundPolicy.Enabled] 的工具都通过 [runOrBackground] 执行：
 * 先在独立作用域里跑满前台等待窗口，窗口内结束则直接返回结果、不落库；
 * 超时仍未结束时原地升级为受管后台任务，释放当前 step 让 agent 继续响应外部消息，
 * 任务结束后将结果落库并通过注册的唤醒回调通知对应会话。
 *
 * 任务取消依赖 Kotlin 协程的结构化取消（`bash` 在 `finally` 杀进程树，HTTP 工具自动中断请求），
 * 因此管理器本身不耦合任何具体工具实现。
 */
class BackgroundTaskManager(
    private val repository: BackgroundTaskRepository,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val clock: Clock = Clock.System,
) : AutoCloseable {
    private class ManagedTask(
        val id: Long,
        val agentId: String,
        val toolName: String,
        val intention: String?,
        val startedAt: Instant,
        val outputMaxBytes: Int,
        val job: Job,
        val progress: ToolTaskProgress,
        val killedByTool: AtomicBoolean = AtomicBoolean(false),
    )

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTasks = ConcurrentHashMap<Long, ManagedTask>()
    private val completionListeners = ConcurrentHashMap<String, CopyOnWriteArrayList<(BackgroundTaskRecord) -> Unit>>()
    private val closed = AtomicBoolean(false)

    /**
     * 启动时调用：把上次进程异常退出或关闭后遗留的 RUNNING 记录统一标为 INTERRUPTED。
     *
     * 后台进程随宿主退出已经不存在，启动时补记终态可以让模型在下次快照里知道旧任务已中断。
     */
    suspend fun recoverInterrupted(): Int {
        val count = repository.markRunningAsInterrupted(
            completedAt = clock.now(),
            summary = "Task interrupted: runtime restarted.",
        )
        if (count > 0) {
            logger.info("Marked {} unfinished background task(s) as interrupted on startup", count)
        }
        return count
    }

    /** 订阅指定 agent 的后台任务完成事件（如 `ChatSession` 用来调用 `scheduler.wake()`），返回取消订阅句柄。 */
    fun onTaskCompleted(
        agentId: String,
        listener: (BackgroundTaskRecord) -> Unit,
    ): () -> Unit {
        val list = completionListeners.computeIfAbsent(agentId) { CopyOnWriteArrayList() }
        list += listener
        return { list -= listener }
    }

    /** 读取指定 agent 当前仍在运行的后台任务快照，供尾部提示词展示。 */
    fun activeTasks(agentId: String): List<ActiveBackgroundTask> = activeTasks.values
        .asSequence()
        .filter { it.agentId == agentId }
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
        .toList()

    /** 返回指定压缩复合游标之后的已完成后台任务时间线，直接接入 [AgentContext.externalTimelines]。 */
    suspend fun completedTimeline(
        agentId: String,
        afterCompletedAt: Instant? = null,
        afterTaskId: Long = 0L,
    ): List<BackgroundTaskRecord> = repository.loadCompletedAfter(agentId, afterCompletedAt, afterTaskId)

    /**
     * 终止指定 agent 归属的运行中后台任务。
     *
     * 按 [agentId] 校验归属，防止不同聊天会话互相误杀任务。
     */
    fun killTask(agentId: String, taskId: Long): KillTaskResult {
        val managed = activeTasks[taskId]
        if (managed == null || managed.agentId != agentId) {
            return KillTaskResult.NotFound("No running background task with id $taskId")
        }
        if (!managed.killedByTool.compareAndSet(false, true)) {
            return KillTaskResult.Killed(taskId)
        }
        logger.info("Killing background task: id={} agentId={} tool={}", taskId, agentId, managed.toolName)
        managed.job.cancel(CancellationException("Killed by kill_task"))
        return KillTaskResult.Killed(taskId)
    }

    /**
     * 先在前台等待 [foregroundWait]，窗口内完成则直接返回结果，超时未完则升级为后台任务继续执行。
     */
    suspend fun runOrBackground(
        agentId: String,
        toolName: String,
        intention: String?,
        foregroundWait: Duration,
        outputMaxBytes: Int,
        block: suspend (ToolTaskProgress) -> ToolOutcome,
    ): RunOrBackgroundResult {
        check(!closed.get()) { "BackgroundTaskManager is closed" }
        require(foregroundWait.isPositive()) { "foregroundWait must be positive" }

        val startedAt = clock.now()
        val progress = ToolTaskProgress()
        val foregroundResult = CompletableDeferred<ToolOutcome>()

        // 用 stateLock + promotingLatch 消除「前台超时瞬间恰好完成」的竞态：
        // 要么前台拿到结果且不写库，要么升级成功后由后台协程负责把终态落盘。
        val stateLock = Any()
        var finished = false
        var promoting = false
        var promotedTask: ManagedTask? = null
        val promotedLatch = CompletableDeferred<ManagedTask?>()

        val job = scope.launch {
            var outcome: ToolOutcome? = null
            var cancelled = false
            var failed = false
            try {
                outcome = block(progress)
            } catch (error: CancellationException) {
                cancelled = true
                // 取消后仍需走下面的终态落盘流程（区分 kill_task 与关机），此处不直接吞掉关机信号
                if (closed.get()) throw error
            } catch (error: Exception) {
                failed = true
                logger.warn("Backgroundable tool execution failed: agentId={} tool={}", agentId, toolName, error)
                outcome = ToolOutcome.error(
                    message = "Tool $toolName failed: ${error.message ?: error::class.simpleName}",
                    stillWorking = true,
                )
            }

            val managed: ManagedTask? = run {
                val immediate = synchronized(stateLock) {
                    if (promotedTask != null) {
                        promotedTask
                    } else if (promoting) {
                        null // 正在写库升级中，切到锁外等 promotedLatch
                    } else {
                        finished = true
                        null
                    }
                }
                if (immediate != null) {
                    immediate
                } else if (synchronized(stateLock) { promoting }) {
                    promotedLatch.await()
                } else {
                    null
                }
            }

            if (managed == null) {
                if (cancelled) {
                    foregroundResult.cancel(CancellationException("Tool execution cancelled"))
                } else {
                    foregroundResult.complete(requireNotNull(outcome))
                }
            } else {
                val terminalStatus = when {
                    managed.killedByTool.get() -> BackgroundTaskStatus.KILLED
                    cancelled -> BackgroundTaskStatus.INTERRUPTED
                    failed -> BackgroundTaskStatus.FAILED
                    else -> BackgroundTaskStatus.COMPLETED
                }
                finalizeBackgroundTask(managed, outcome, terminalStatus)
            }
        }

        val quickOutcome = try {
            withTimeoutOrNull(foregroundWait) { foregroundResult.await() }
        } catch (error: CancellationException) {
            val shouldCancelJob = synchronized(stateLock) { promotedTask == null && !promoting }
            if (shouldCancelJob) {
                job.cancel(error)
            }
            throw error
        }

        if (quickOutcome != null) {
            return RunOrBackgroundResult.Completed(quickOutcome)
        }

        val alreadyFinished = synchronized(stateLock) {
            if (finished) {
                true
            } else {
                promoting = true
                false
            }
        }
        if (alreadyFinished) {
            return RunOrBackgroundResult.Completed(foregroundResult.await())
        }

        val managed = try {
            val taskId = repository.insertRunning(
                agentId = agentId,
                toolName = toolName,
                intention = intention,
                startedAt = startedAt,
            )
            ManagedTask(
                id = taskId,
                agentId = agentId,
                toolName = toolName,
                intention = intention,
                startedAt = startedAt,
                outputMaxBytes = outputMaxBytes,
                job = job,
                progress = progress,
            ).also { created ->
                activeTasks[taskId] = created
                // 输出路径在工具启动时已经确定，这里只记录 taskId，让完成通知与 active 快照能对应起来
                progress.markBackgrounded(taskId)
                synchronized(stateLock) {
                    promotedTask = created
                }
                promotedLatch.complete(created)
            }
        } catch (error: Throwable) {
            promotedLatch.complete(null)
            job.cancel(CancellationException("Failed to promote task to background", error))
            throw error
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
                repository.markFinished(
                    taskId = managed.id,
                    status = status,
                    completedAt = completedAt,
                    finalSummary = limitedSummary,
                    outputPath = outputPath,
                )
                val record = BackgroundTaskRecord(
                    id = managed.id,
                    agentId = managed.agentId,
                    toolName = managed.toolName,
                    intention = managed.intention,
                    status = status,
                    startedAt = managed.startedAt,
                    completedAt = completedAt,
                    finalSummary = limitedSummary,
                    outputPath = outputPath,
                )
                activeTasks.remove(managed.id)
                logger.info(
                    "Background task finished: id={} agentId={} tool={} status={}",
                    managed.id, managed.agentId, managed.toolName, status,
                )
                notifyCompleted(record)
            } catch (error: Throwable) {
                activeTasks.remove(managed.id)
                logger.error(
                    "Failed to finalize background task: id={} agentId={} tool={}",
                    managed.id, managed.agentId, managed.toolName, error,
                )
            }
        }
    }

    private fun notifyCompleted(record: BackgroundTaskRecord) {
        val listeners = completionListeners[record.agentId] ?: return
        for (listener in listeners) {
            runCatching { listener(record) }.onFailure { error ->
                logger.warn("Background task completion listener failed: agentId={} taskId={}", record.agentId, record.id, error)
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val runningJobs = activeTasks.values.map { it.job }
        activeTasks.clear()
        completionListeners.clear()
        scope.cancel(CancellationException("BackgroundTaskManager closed"))
        if (runningJobs.isEmpty()) return

        // 等活跃协程的取消回调与 finally（如 bash 杀进程树、关流）执行完再退出 JVM，避免关机钩子过早返回留下孤儿进程
        val drained = runBlocking {
            withTimeoutOrNull(SHUTDOWN_WAIT_MS) {
                runningJobs.joinAll()
                true
            } ?: false
        }
        if (!drained) {
            logger.warn("Timed out waiting {}ms for {} background task(s) to exit during shutdown", SHUTDOWN_WAIT_MS, runningJobs.size)
        }
    }

    private companion object {
        const val SHUTDOWN_WAIT_MS = 3_000L
    }
}
