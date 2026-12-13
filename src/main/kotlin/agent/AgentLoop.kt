package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * 通用 agent 执行循环。
 *
 * 聊天、图片识别都使用该类，差别只在它绑定的 [AgentContext]（外部世界来源和 journal）以及创建时装配的 [tools]。
 *
 * agent 执行循环由自己管理，对外暴露 [state]、[start]、[interrupt]
 * 和 [runAndAwait]。状态按 [AgentState.IDLE] < [AgentState.REASONING] < [AgentState.ACTING] <
 * [AgentState.COMPACTING] 递增，
 * 没有显式「turn」边界：启动后每个 step 先进入 [AgentState.REASONING] 调模型，收到首个工具调用开始时切到
 * [AgentState.ACTING] 并持续到工具执行结束；继续下一个 step 时回到 [AgentState.REASONING]，
 * 直到模型不再要求继续，或达到 [maxSteps] 后回到 [AgentState.IDLE]；期间外部消息随时可以进入下一次 snapshot。
 *
 * 每个 step 的 `completeStep` 落盘之后按上下文占用决定下一步：超过压缩水位就在回到推理前进入
 * [AgentState.COMPACTING] 压一次（不允许打断）；超过模型窗口则停下并通知外层摘除这个 agent，
 * 不再继续调模型。
 *
 * step 是模型调用边界。每个 step 结束时，assistant 消息和工具调用/工具结果会作为一个原子单位
 * 写进 [AgentContext]；工具执行期间到达的外部消息时间戳更晚，会排在这个 step 之后。
 */
class AgentLoop(
    val id: String,
    private val context: AgentContext,
    private val llm: LlmApi,
    val tools: List<AgentTool>,
    private val maxSteps: Int = 16,
    private val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,
    private val clock: Clock = Clock.System,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val backgroundTasks: BackgroundTaskManager? = null,
    private val backgroundThreshold: Duration? = null,
    private val compaction: ContextCompactor? = null,
    /** 模型窗口；为 null 时不做用满判定。 */
    private val contextWindowTokens: Long? = null,
    /** 上下文用满时在运行协程里同步调用，回调方通常就是 [AgentRegistry]。 */
    private val onContextOverflow: (ContextOverflow) -> Unit = {},
) : AutoCloseable {
    init {
        require(context.agentId == id) {
            "Context belongs to ${context.agentId}, expected $id"
        }
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
    }

    //region 运行状态与对外属性

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()
    @Volatile private var closed = false
    private var run: Job? = null

    private val _state = MutableStateFlow<AgentState>(AgentState.IDLE)

    /** 外部能看到的唯一执行状态。调度器订阅它，在回到 IDLE 时重新判断。 */
    val state: StateFlow<AgentState> = _state.asStateFlow()

    /** 上下文用满的现场；不为 null 表示这个 loop 已经停下，不会再发起运行。 */
    @Volatile
    var overflow: ContextOverflow? = null
        private set

    /** 最近一次创建、启动或结束运行的时刻。供自动回收。 */
    @Volatile
    var lastActiveAt: Instant = clock.now()
        private set

    //endregion

    //region 对外生命周期控制

    /**
     * 请求开始执行。只有处于空闲且未关闭时才会成功，返回 false 表示已经在跑或已关闭。
     *
     * IDLE -> REASONING 的切换和协程启动都在这里完成；协程收尾时自己把状态改回 IDLE。
     */
    fun start(): Boolean = startInternal() != null

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 我们暂时取最后一轮的 assistant message 作为返回值，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时返回 null，具体错误记录在日志里。
     */
    suspend fun runAndAwait(): LlmMessage.Assistant? {
        check(!closed) { "Agent $id is closed" }
        val active = startInternal() ?: run {
            check(!closed) { "Agent $id is closed" }
            error("Agent $id is already running")
        }
        return try {
            active.completion.await()
        } catch (error: CancellationException) {
            active.job.cancel(error)
            throw error
        }
    }

    /**
     * 请求打断当前执行。
     *
     * 只在 [AgentState.REASONING] 时允许打断并返回 true；处于 [AgentState.ACTING]（已开始调用或执行工具）、
     * [AgentState.COMPACTING] 或 [AgentState.IDLE] 时直接失败并返回 false。状态回到 IDLE 仍由执行协程自己完成。
     */
    fun interrupt(): Boolean = synchronized(lifecycleLock) {
        if (_state.value != AgentState.REASONING) return false
        val current = run ?: return false
        current.cancel()
        true
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            scope.cancel()
        }
    }

    /**
     * 仅在空闲时关闭循环，避免淘汰判定与并发启动之间出现竞态。
     *
     * [canClose] 在外层持有同一把锁时求值，让「空闲」与「没有运行中后台任务」成为一个原子判定。
     */
    internal fun closeIfIdle(canClose: () -> Boolean): Boolean = synchronized(lifecycleLock) {
        if (closed || _state.value != AgentState.IDLE) return false
        if (!canClose()) return false
        closed = true
        scope.cancel()
        true
    }

    //endregion

    //region 协程启动与状态切换

    private data class ActiveRun(
        val job: Job,
        val completion: CompletableDeferred<LlmMessage.Assistant?>,
    )

    // 写所有synchronized(同一个对象)的代码块都会被强制顺序执行，防止并发启动/关闭/打断导致状态混乱。

    private fun startInternal(): ActiveRun? = synchronized(lifecycleLock) {
        if (closed) return null
        if (!_state.compareAndSet(AgentState.IDLE, AgentState.REASONING)) return null
        lastActiveAt = clock.now()
        val completion = CompletableDeferred<LlmMessage.Assistant?>()
        val lastResult = AtomicReference<LlmMessage.Assistant?>(null) // 暂存本次 runLoop 的返回值
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                lastResult.set(runLoop())
            } catch (error: CancellationException) {
                // 取消异常要继续往上抛给协程框架
                throw error
            } catch (error: Exception) {
                // 炸了。
                logger.error("Agent loop failed: agentId={}", id, error)
            }
        }
        // 如果 job 刚入队还没进 try 就撞上 interrupt() 或关机 close()，finally 不会执行，
        // 会导致状态卡死在 REASONING、runAndAwait() 永久挂起
        // 这里用 invokeOnCompletion 作为兜底，让 ctrl+c 退出程序的时候能正常结束，不卡死
        job.invokeOnCompletion {
            synchronized(lifecycleLock) {
                if (run === job) run = null
                lastActiveAt = clock.now()
                _state.value = AgentState.IDLE
            }
            completion.complete(lastResult.get())
        }
        run = job
        job.start()
        ActiveRun(job, completion)
    }

    private fun enterReasoning() {
        synchronized(lifecycleLock) {
            if (run?.isActive == true && _state.value != AgentState.IDLE) {
                _state.value = AgentState.REASONING
            }
        }
    }

    private fun enterActing() {
        synchronized(lifecycleLock) {
            if (run?.isActive == true && _state.value == AgentState.REASONING) {
                _state.value = AgentState.ACTING
            }
        }
    }

    private fun enterCompacting() {
        synchronized(lifecycleLock) {
            if (run?.isActive == true && _state.value != AgentState.IDLE) {
                _state.value = AgentState.COMPACTING
            }
        }
    }

    //endregion

    //region 主执行循环与模型调用

    private suspend fun runLoop(): LlmMessage.Assistant {
        val toolsByName = tools.associateBy { it.name }
        var stepCount = 0
        var lastAssistant: List<LlmOutputContent> = emptyList()
        var compactionFailed = false
        while (stepCount < maxSteps) {
            currentCoroutineContext().ensureActive()
            enterReasoning()

            val snapshot = context.snapshot()
            val result = requestCompletion(snapshot)
            val assistant = result.content
            lastAssistant = assistant
            val toolCalls = assistant.filterIsInstance<LlmOutputContent.ToolCall>()

            // 纯文本直接结束的分支也落一个完整的空结果 step，与工具分支合流到压缩判定后再退出。
            val step = context.beginStep(snapshot, llm.config.model, assistant, result.usage)
            val toolResults = if (toolCalls.isEmpty()) {
                emptyList()
            } else {
                // 兜底：即使底层实现未先发出 ToolCallDelta，执行工具前也必须处于 ACTING。
                enterActing()
                try {
                    executeTools(toolCalls, toolsByName)
                } catch (error: CancellationException) {
                    runCatching { context.abortStep(step) }
                    throw error
                }
            }

            context.completeStep(step, toolResults)
            stepCount++

            if (handleContextBudget(snapshot, step, result.usage, compactionFailed)) {
                compactionFailed = true
            }
            overflow?.let { reason ->
                onContextOverflow(reason)
                return LlmMessage.Assistant(lastAssistant)
            }

            if (toolCalls.isEmpty()) return LlmMessage.Assistant(lastAssistant)
            if (toolResults.none { it.stillWorking }) return LlmMessage.Assistant(lastAssistant)
        }

        // TODO: 达到 maxSteps 且还有 stillWorking 的工具时，应由调度器在本轮结束后再次拉起，
        // 或者在这里显式 wake；当前先让它回到 IDLE，交给下一次外部事件。
        logger.warn(
            "Agent loop reached maxSteps without settling: agentId={} maxSteps={}",
            id,
            maxSteps,
        )
        return LlmMessage.Assistant(lastAssistant)
    }

    /**
     * step 落盘后按剩余的上下文空间决定接下来怎么办。
     *
     * 有压缩策略的 agent 只会得到「继续」或「压一次」，压不下来也不会被拆；没有压缩策略的
     * 才会在超过模型窗口时用满，交给外层摘除。
     *
     * 返回 true 表示这次压缩失败了。调用方据此在本轮 run 剩下的 step 里不再发起压缩，等下一轮 run 重新判断。
     */
    private suspend fun handleContextBudget(
        snapshot: AgentContext.Snapshot,
        completedStep: AgentStep,
        usage: LlmUsage,
        compactionFailed: Boolean,
    ): Boolean {
        val estimated = usage.inputTokens.takeIf { it > 0L }
            ?.plus(TokenEstimator.estimateEntry(completedStep))
            ?: snapshot.estimatedTokens
        val decision = decideContextBudget(estimated, compaction?.maxContextTokens, contextWindowTokens)
        return when (decision) {
            CompactionDecision.WithinBudget -> false
            CompactionDecision.Compact -> {
                if (compactionFailed) return false
                enterCompacting()
                requireNotNull(compaction).compactIfNeeded() == CompactionOutcome.Failed
            }
            is CompactionDecision.Overflow -> {
                overflow = ContextOverflow(decision.estimatedTokens, decision.contextWindowTokens)
                false
            }
        }
    }

    /**
     * TODO(ToolChoice): 协议层目前只会把 FORCE / NONE 写进请求。
     * LOCAL_FORCE / LOCAL_NONE 需要在这里用提示词约束工具选择，并在模型没有按规则调用时本地重试。
     */
    private suspend fun requestCompletion(snapshot: AgentContext.Snapshot): LlmResult {
        val call = LlmCall(
            messages = snapshot.messages,
            system = snapshot.system,
            tools = tools.map { it.toLlmTool() },
        )
        var completed: LlmResult? = null
        llm.execute(call).collect { event ->
            when (event) {
                is LlmEvent.ToolCallDelta -> enterActing()
                is LlmEvent.Completed -> {
                    if (event.result.content.any { it is LlmOutputContent.ToolCall }) {
                        enterActing()
                    }
                    completed = event.result
                }

                else -> Unit
            }
        }
        return requireNotNull(completed) { "LLM stream finished without Completed event" }
    }

    //endregion

    //region 工具校验与泳道调度

    private data class PreparedToolCall(
        val index: Int,
        val call: LlmOutputContent.ToolCall,
        val tool: AgentTool,
        val arguments: JsonElement,
        val intention: String?,
    )

    /**
     * 先批量校验本 step 的所有工具调用，再按 [ToolExecutionLane] 并发调度执行。
     *
     * [ToolExecutionLane.PRELUDE] 先串行跑完，随后并行启动 WRITER、READONLY、MESSAGE 与 SERIAL 泳道；
     * 声明了 `waitForWriters` 的调用会等待 WRITER 泳道完成后再开始。最终结果仍按模型输出的原始顺序写回，
     * 保证 journal 里的 assistant/toolResult 始终配对且顺序稳定。
     */
    private suspend fun executeTools(
        calls: List<LlmOutputContent.ToolCall>,
        toolsByName: Map<String, AgentTool>,
    ): List<StepEntry.ToolResult> {
        val results = AtomicReferenceArray<StepEntry.ToolResult>(calls.size)
        val prelude = ArrayList<PreparedToolCall>()
        val writers = ArrayList<PreparedToolCall>()
        val readonly = ArrayList<PreparedToolCall>()
        val messages = ArrayList<PreparedToolCall>()
        val serial = ArrayList<PreparedToolCall>()

        // 逐个校验参数并按泳道分桶
        for ((index, call) in calls.withIndex()) {
            currentCoroutineContext().ensureActive()
            val tool = toolsByName[call.name]
            if (tool == null) {
                results.set(index, errorToolResult(call.callId, "Unknown tool: ${call.name}"))
                continue
            }

            val (intention, cleanArguments) = if (tool.backgroundPolicy is ToolBackgroundPolicy.Enabled) {
                extractAndStripIntention(call.arguments)
            } else {
                null to call.arguments
            }

            val validationErrors = try {
                tool.validate(cleanArguments)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Tool validation failed: agentId={} tool={} callId={}",
                    id,
                    call.name,
                    call.callId,
                    error,
                )
                results.set(
                    index,
                    errorToolResult(
                        call.callId,
                        "Tool ${call.name} validation failed: ${error.message ?: error::class.simpleName}",
                    ),
                )
                continue
            }

            if (validationErrors.isNotEmpty()) {
                logger.warn(
                    "Tool arguments rejected: agentId={} tool={} callId={} errors={}",
                    id,
                    call.name,
                    call.callId,
                    validationErrors,
                )
                results.set(
                    index,
                    errorToolResult(
                        call.callId,
                        "Arguments do not match schema: ${validationErrors.joinToString("; ")}",
                    ),
                )
                continue
            }

            val prepared = PreparedToolCall(
                index = index,
                call = call,
                tool = tool,
                arguments = cleanArguments,
                intention = intention,
            )
            when (tool.executionPolicy.lane) {
                ToolExecutionLane.PRELUDE -> prelude += prepared
                ToolExecutionLane.WRITER -> writers += prepared
                ToolExecutionLane.READONLY -> readonly += prepared
                ToolExecutionLane.MESSAGE -> messages += prepared
                ToolExecutionLane.SERIAL -> serial += prepared
            }
        }

        // PRELUDE 必须在其余任何泳道之前全部完成（如 enter_focus 先置位，后续发消息才能立即看到）
        for (item in prelude) {
            executePrepared(item, results)
        }

        coroutineScope {
            // WRITER 内部的业务异常会被转成 ToolResult，正常情况下这个屏障总会释放
            val writersJob = launch {
                for (item in writers) {
                    executePrepared(item, results)
                }
            }

            for (item in readonly) {
                launch {
                    if (shouldWaitForWriters(item)) writersJob.join()
                    executePrepared(item, results)
                }
            }

            launch {
                for (item in messages) {
                    if (shouldWaitForWriters(item)) writersJob.join()
                    executePrepared(item, results)
                }
            }

            launch {
                for (item in serial) {
                    if (shouldWaitForWriters(item)) writersJob.join()
                    executePrepared(item, results)
                }
            }
        }

        return List(calls.size) { index -> checkNotNull(results.get(index)) }
    }

    private fun shouldWaitForWriters(item: PreparedToolCall): Boolean = try {
        item.tool.executionPolicy.waitForWriters(item.arguments)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn(
            "waitForWriters predicate failed, falling back to waiting: agentId={} tool={} callId={}",
            id,
            item.call.name,
            item.call.callId,
            error,
        )
        true
    }

    private fun errorToolResult(callId: String, message: String): StepEntry.ToolResult {
        val outcome = ToolOutcome.error(message, stillWorking = true)
        return StepEntry.ToolResult(
            callId = callId,
            content = outcome.content,
            stillWorking = outcome.stillWorking,
        )
    }

    //endregion

    //region 单工具执行与后台转入

    private suspend fun executePrepared(
        item: PreparedToolCall,
        results: AtomicReferenceArray<StepEntry.ToolResult>,
    ) {
        currentCoroutineContext().ensureActive()
        val call = item.call
        val bgPolicy = item.tool.backgroundPolicy
        val bgManager = backgroundTasks
        val bgWait = backgroundThreshold

        val rawOutcome = if (bgManager != null && bgWait != null && bgPolicy is ToolBackgroundPolicy.Enabled) {
            // 后台路径（可转后台的工具。跑一段时间后会被后台管理器接管，前台协程返回 stillWorking=true 的结果）
            val resolvedIntention = item.intention
                ?: runCatching { bgPolicy.defaultIntention(item.arguments) }.getOrNull()
            when (
                val runResult = bgManager.runOrBackground(
                    toolName = call.name,
                    intention = resolvedIntention,
                    foregroundWait = bgWait,
                    outputMaxBytes = toolOutputMaxBytes,
                    // 异常交给后台管理器接住：它要据此把任务标成 FAILED 而不是 COMPLETED。
                    // 前台同步路径由 invokeTool 兜底成工具错误结果。
                    block = { item.tool.execute(item.arguments) },
                )
            ) {
                is RunOrBackgroundResult.Completed -> runResult.outcome
                is RunOrBackgroundResult.Backgrounded -> formatBackgroundedOutcome(runResult)
            }
        } else {
            // 前台路径
            invokeTool(item)
        }

        val finalOutcome = outputLimiter.limitOutcome(call.name, rawOutcome, toolOutputMaxBytes)

        results.set(
            item.index,
            StepEntry.ToolResult(
                callId = call.callId,
                content = finalOutcome.content,
                stillWorking = finalOutcome.stillWorking,
            ),
        )
    }

    /** 执行单个工具并把业务异常兜底成工具错误结果；取消信号继续向上抛给结构化并发。 */
    private suspend fun invokeTool(item: PreparedToolCall): ToolOutcome = try {
        item.tool.execute(item.arguments)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn(
            "Tool execution failed: agentId={} tool={} callId={}",
            id,
            item.call.name,
            item.call.callId,
            error,
        )
        ToolOutcome.error(
            message = "Tool ${item.call.name} failed: ${error.message ?: error::class.simpleName}",
            stillWorking = true,
        )
    }

    private fun formatBackgroundedOutcome(result: RunOrBackgroundResult.Backgrounded): ToolOutcome {
        val text = buildString {
            append("status: running_in_background\n")
            append("task_id: ${result.taskId}\n")
            if (!result.outputPath.isNullOrBlank()) {
                append("output_file: ${result.outputPath}\n")
            }
            append(
                "message: Command is still running and has been moved to a background task. " +
                    "You will be notified automatically when it finishes. Use kill_task to cancel.",
            )
            if (result.liveSummary.isNotBlank()) {
                append("\n\n")
                append(result.liveSummary)
            }
        }
        return ToolOutcome.text(text = text, stillWorking = true)
    }

    //endregion
}

//region 对外公开类型

/**
 * agent 的执行状态。
 *
 * 枚举声明顺序代表推进深度（`IDLE < REASONING < ACTING < COMPACTING`），可直接比较大小；请保持顺序不变。
 */
enum class AgentState {
    /** 没有正在执行，可以被调度器拉起。 */
    IDLE,

    /** 正在调用模型推理，尚未收到工具调用开始，允许被打断。 */
    REASONING,

    /** 已收到工具调用开始或正在执行工具，不允许被打断。 */
    ACTING,

    /** 正在做 step 后的上下文压缩，不允许被打断；完成后回到 REASONING 或 IDLE。 */
    COMPACTING,
}

//endregion
