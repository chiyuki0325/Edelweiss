package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.RunOrBackgroundResult
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolBackgroundPolicy
import ink.chyk.edelweiss.agent.tool.ToolContinuation
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.llm.ModelRequest
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.llm.RetrySignal
import ink.chyk.edelweiss.util.ExecutionError
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory

/**
 * 通用 agent 执行循环。
 *
 * 聊天、图片识别都使用该类，差别只在它绑定的 [AgentContext]（外部世界来源和 journal）以及创建时装配的 [tools]。
 *
 * agent 执行循环由自己管理，对外暴露 [state]、[start]、[interrupt]
 * 和 [runAndAwait]。状态按 [AgentState.IDLE] < [AgentState.REASONING] < [AgentState.ACTING] <
 * [AgentState.AFTER_STEP] 递增，
 * 没有显式「turn」边界：启动后每个 step 先进入 [AgentState.REASONING] 调模型，收到首个工具调用开始时切到
 * [AgentState.ACTING] 并持续到工具执行结束；继续下一个 step 时回到 [AgentState.REASONING]，
 * 直到模型不再要求继续，或达到 [maxSteps] 后回到 [AgentState.IDLE]；期间外部消息随时可以进入下一次 snapshot。
 *
 * step 是模型调用边界。每个 step 结束时，assistant 消息和工具调用/工具结果会作为一个原子单位
 * 写进 [AgentContext]；工具执行期间落盘的外部消息序号更大，会排在这个 step 之后。
 *
 * 每个 step 落盘之后进入不可打断的 [AgentState.AFTER_STEP]，把这一步的结果交给装配进来的 [hooks]。
 * 上下文压缩、上下文用满判定都跑在这里，hook 要求停下时本次运行就此收尾。
 *
 * 每次从 IDLE 启动都会清空 [tempStates]，运行的拦截切点交给静态装配的 [hooks]，
 * 只读运行事件（如 [AgentEvent.RunEnded]）交给动态注册的 [addEventListener]。
 */
class AgentLoop(
    val id: String,
    private val context: AgentContext,
    private val llm: LlmApi,
    private val chatId: String,
    val tools: List<AgentTool>,
    private val tempStates: TemporaryStates,
    private val hooks: List<AgentHook> = emptyList(),
    private val maxSteps: Int = 16,
    private val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,
    private val clock: Clock = Clock.System,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val backgroundTasks: BackgroundTaskManager? = null,
    private val backgroundThreshold: Duration? = null,
    maxConcurrentToolCalls: Int = AgentSpec.DEFAULT_MAX_CONCURRENT_TOOL_CALLS,
    private val runRepository: AgentRunRepository? = null,
) : AutoCloseable {
    private val toolCallLimiter: Semaphore

    init {
        require(context.agentId == id) {
            "Context belongs to ${context.agentId}, expected $id"
        }
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
        require(maxConcurrentToolCalls > 0) { "maxConcurrentToolCalls must be positive" }
        toolCallLimiter = Semaphore(maxConcurrentToolCalls)
    }

    //region 运行状态与对外属性

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()
    @Volatile private var closed = false
    @Volatile private var closing = false
    private var run: Job? = null

    private val _state = MutableStateFlow<AgentState>(AgentState.IDLE)

    /** 外部能看到的唯一执行状态。只用来读，结算不要依赖它：StateFlow 会合并掉瞬时变化。 */
    val state: StateFlow<AgentState> = _state.asStateFlow()

    // 动态只读事件监听。不用 StateFlow：一次运行可能瞬间完成，值合并会把状态变化吞掉。
    // 复制后遍历，监听器里注销自己也不会改变本次通知的集合。
    private val eventListeners = CopyOnWriteArrayList<(AgentEvent) -> Unit>()

    /** 最近一次创建、启动或结束运行的时刻。供自动回收。 */
    @Volatile
    var lastActiveAt: Instant = clock.now()
        private set

    @Volatile
    var lastRequest: AgentRequest? = null
        private set

    @Volatile
    var cacheUsage = AgentCacheUsage()
        private set

    //endregion

    //region 对外生命周期控制

    /**
     * 请求开始执行。只有处于空闲且未关闭时才会成功，返回 false 表示已经在跑或已关闭。
     *
     * IDLE -> REASONING 的切换和协程启动都在这里完成；协程收尾时自己把状态改回 IDLE。
     */
    fun start(reasons: List<RunTrigger> = emptyList()): Boolean = startInternal(reasons) != null

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 我们暂时取最后一轮的 assistant message 作为返回内容，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时 [RunResult.assistant] 为 null，结束原因写在 [RunResult.reason] 里。
     */
    suspend fun runAndAwait(): RunResult {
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
     * [AgentState.AFTER_STEP] 或 [AgentState.IDLE] 时直接失败并返回 false。状态回到 IDLE 仍由执行协程自己完成。
     */
    fun interrupt(): Boolean = synchronized(lifecycleLock) {
        if (_state.value != AgentState.REASONING) return false
        val current = run ?: return false
        current.cancel()
        true
    }

    override fun close() = finishClose()

    /**
     * 仅在空闲时关闭循环，避免淘汰判定与并发启动之间出现竞态。
     *
     * [canClose] 在外层持有同一把锁时求值，让「空闲」与「没有运行中后台任务」成为一个原子判定。
     */
    internal fun closeIfIdle(canClose: () -> Boolean): Boolean {
        if (!beginClose(canClose = canClose)) return false
        finishClose()
        return true
    }

    /**
     * 关闭的第一阶段：在生命周期锁内确认条件并置位，阻止之后的新运行。
     *
     * 调用方在 [finishClose] 之前可以安全地调用外部关闭回调；回调里的调度器不会反过来
     * 在持锁状态下等待这把生命周期锁。
     */
    internal fun beginClose(
        requireIdle: Boolean = true,
        canClose: () -> Boolean = { true },
    ): Boolean = synchronized(lifecycleLock) {
        if (closed || closing) return false
        if (requireIdle && _state.value != AgentState.IDLE) return false
        if (!canClose()) return false
        closing = true
        true
    }

    /** 关闭的第二阶段：释放协程作用域并标记为已关闭。 */
    internal fun finishClose() {
        synchronized(lifecycleLock) {
            if (closed) return
            closing = true
            closed = true
            lastRequest = null
            scope.cancel()
        }
    }


    //endregion

    //region 协程启动与状态切换

    private data class ActiveRun(
        val job: Job,
        val completion: CompletableDeferred<RunResult>,
    )

    /** [runLoop] 正常返回时带出的收尾信息；被打断或抛异常时没有。[Agent] 内部使用 */
    private data class LoopResult(
        val reason: RunEndReason,
        val assistant: LlmMessage.Assistant,
        val handledThrough: Long? = null,
    )

    // 写所有synchronized(同一个对象)的代码块都会被强制顺序执行，防止并发启动/关闭/打断导致状态混乱。

    private fun startInternal(reasons: List<RunTrigger> = emptyList()): ActiveRun? = synchronized(lifecycleLock) {
        if (closed || closing) return null
        if (!_state.compareAndSet(AgentState.IDLE, AgentState.REASONING)) return null
        logger.info("Agent state: agentId={} {} -> {}", id, AgentState.IDLE, AgentState.REASONING)
        tempStates.clear()
        lastActiveAt = clock.now()
        val completion = CompletableDeferred<RunResult>()
        val lastResult = AtomicReference<RunResult?>(null) // 暂存本次运行的收尾结果
        val execution = AgentRunContext()
        val startedAt = lastActiveAt
        val startErrors = mutableListOf<Pair<AgentHook, Throwable>>()
        val job = scope.launch(execution, start = CoroutineStart.LAZY) {
            try {
                runRepository?.begin(execution.id, id, chatId, startedAt, reasons)
                for ((hook, error) in startErrors) recordHookError(hook, "onRunStart", error)
                emitEvent(AgentEvent.RunStarted(reasons))
                lastResult.set(runToResult())
            } catch (error: CancellationException) {
                // 取消异常要继续往上抛给协程框架
                throw error
            } catch (error: Exception) {
                // 炸了。
                logger.error("Agent loop failed: agentId={}", id, error)
                lastResult.set(RunResult(null, RunEndReason.FAILED, error))
            } finally {
                val result = lastResult.get()
                runRepository?.end(
                    execution.id, clock.now(), result?.reason ?: RunEndReason.INTERRUPTED, result?.error, llm.config.apiKey,
                )
            }
        }
        // 如果 job 刚入队还没进 try 就撞上 interrupt() 或关机 close()，finally 不会执行，
        // 会导致状态卡死在 REASONING、runAndAwait() 永久挂起
        // 这里用 invokeOnCompletion 作为兜底，让 ctrl+c 退出程序的时候能正常结束，不卡死
        job.invokeOnCompletion {
            synchronized(lifecycleLock) {
                if (run === job) run = null
                lastActiveAt = clock.now()
                val previous = _state.value
                _state.value = AgentState.IDLE
                if (previous != AgentState.IDLE) {
                    logger.info("Agent state: agentId={} {} -> {}", id, previous, AgentState.IDLE)
                }
            }
            val loopResult = lastResult.get()
            val result = when {
                loopResult != null -> loopResult
                job.isCancelled -> RunResult(null, RunEndReason.INTERRUPTED)
                else -> RunResult(null, RunEndReason.FAILED)
            }
            // 锁已经释放，监听器里可以直接调 start() / interrupt()。
            emitEvent(AgentEvent.RunEnded(result.reason, result.error?.toString(), context.handledUpToSeq))
            completion.complete(result)
        }
        run = job
        notifyRunStart(startErrors)
        job.start()
        ActiveRun(job, completion)
    }

    private fun enterReasoning() {
        synchronized(lifecycleLock) {
            val previous = _state.value
            if (run?.isActive == true && previous != AgentState.IDLE) {
                _state.value = AgentState.REASONING
                if (previous != AgentState.REASONING) {
                    logger.info("Agent state: agentId={} {} -> {}", id, previous, AgentState.REASONING)
                }
            }
        }
    }

    private fun enterActing() {
        synchronized(lifecycleLock) {
            if (run?.isActive == true && _state.value == AgentState.REASONING) {
                _state.value = AgentState.ACTING
                logger.info("Agent state: agentId={} {} -> {}", id, AgentState.REASONING, AgentState.ACTING)
            }
        }
    }

    private fun enterAfterStep() {
        synchronized(lifecycleLock) {
            val previous = _state.value
            if (run?.isActive == true && previous != AgentState.IDLE) {
                _state.value = AgentState.AFTER_STEP
                if (previous != AgentState.AFTER_STEP) {
                    logger.info("Agent state: agentId={} {} -> {}", id, previous, AgentState.AFTER_STEP)
                }
            }
        }
    }

    //endregion

    //region 主执行循环与模型调用

    /** 执行一轮并调用收尾钩子；正常收尾、跑满步数和循环异常都经过这里，取消不经过。 */
    private suspend fun runToResult(): RunResult {
        var handledThrough: Long? = null
        val result = try {
            val loopResult = runLoop()
            handledThrough = loopResult.handledThrough
            RunResult(loopResult.assistant, loopResult.reason)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error("Agent loop failed: agentId={}", id, error)
            RunResult(null, RunEndReason.FAILED, error)
        }
        for (hook in hooks) {
            runHook(hook, "onRunEnd") { it.onRunEnd(result) }
        }
        if (result.reason == RunEndReason.COMPLETED) {
            currentCoroutineContext().ensureActive()
            context.markHandled(requireNotNull(handledThrough))
        }
        return result
    }

    private suspend fun runLoop(): LoopResult {
        val runId = checkNotNull(currentCoroutineContext()[AgentRunContext]).id
        val toolsByName = tools.associateBy { it.name }
        var stepCount = 0
        var lastAssistant: List<LlmOutputContent> = emptyList()
        while (stepCount < maxSteps) {
            currentCoroutineContext().ensureActive()
            enterReasoning()

            var snapshot = context.snapshot()
            var refreshes = 0
            while (true) {
                when (runBeforeStep(snapshot)) {
                    PreStepDecision.Proceed -> break
                    PreStepDecision.Stop -> return LoopResult(RunEndReason.STOPPED, LlmMessage.Assistant(lastAssistant))
                    PreStepDecision.RefreshSnapshot -> {
                        if (refreshes >= MAX_PRE_STEP_REFRESHES) {
                            logger.warn(
                                "Agent loop exceeded max pre-step snapshot refreshes: agentId={} refreshes={}",
                                id,
                                refreshes,
                            )
                            return LoopResult(RunEndReason.STOPPED, LlmMessage.Assistant(lastAssistant))
                        }
                        refreshes++
                        snapshot = context.snapshot()
                    }
                }
            }
            val result = requestCompletion(snapshot, runId)
            val assistant = result.content
            lastAssistant = assistant
            val toolCalls = assistant.filterIsInstance<LlmOutputContent.ToolCall>()

            // 纯文本直接结束的分支也落一个完整的空结果 step，与工具分支合流到 step 后的 hook 再退出。
            val step = context.beginStep(snapshot, llm.config.model, assistant, result.usage)
            val toolResults = if (toolCalls.isEmpty()) {
                emptyList()
            } else {
                // 兜底：即使底层实现未先发出 ToolCallDelta，执行工具前也必须处于 ACTING。
                enterActing()
                try {
                    executeTools(runId, step.seq, toolCalls, toolsByName)
                } catch (error: CancellationException) {
                    runCatching { context.abortStep(step) }
                    throw error
                }
            }

            val completed = context.completeStep(step, toolResults)
            stepCount++

            val stopRequested = runAfterStep(StepCompletion(snapshot, completed, result.usage)) == StepDecision.Stop
            val willContinue = !stopRequested && toolCalls.isNotEmpty() &&
                toolResults.any { it.stillWorking } && stepCount < maxSteps
            emitEvent(
                AgentEvent.StepCompleted(
                    stepNumber = stepCount,
                    willContinue = willContinue,
                    readUpToSeq = snapshot.readUpToSeq,
                    step = completed,
                ),
            )
            if (stopRequested) {
                return LoopResult(RunEndReason.STOPPED, LlmMessage.Assistant(lastAssistant))
            }

            if (toolResults.none { it.stillWorking }) {
                return LoopResult(RunEndReason.COMPLETED, LlmMessage.Assistant(lastAssistant), snapshot.readUpToSeq)
            }
        }

        // TODO: 达到 maxSteps 且还有 stillWorking 的工具时，应由调度器在本轮结束后再次拉起，
        // 或者在这里显式 wake；当前先让它回到 IDLE，交给下一次外部事件。
        logger.warn(
            "Agent loop reached maxSteps without settling: agentId={} maxSteps={}",
            id,
            maxSteps,
        )
        return LoopResult(RunEndReason.MAX_STEPS, LlmMessage.Assistant(lastAssistant))
    }

    /**
     * 在发起模型请求之前把当前快照交给各个 [AgentHook.beforeStep]。
     *
     * 任一 hook 要求停下就立刻返回 [PreStepDecision.Stop]；有 hook 更新了上下文（例如前置同步压缩）
     * 时返回 [PreStepDecision.RefreshSnapshot]，由外层在发请求前重新取一次快照。
     */
    private suspend fun runBeforeStep(snapshot: AgentContext.Snapshot): PreStepDecision {
        var refresh = false
        for (hook in hooks) {
            when (runHook(hook, "beforeStep") { it.beforeStep(snapshot) } ?: continue) {
                PreStepDecision.Proceed -> Unit
                PreStepDecision.RefreshSnapshot -> refresh = true
                PreStepDecision.Stop -> return PreStepDecision.Stop
            }
        }
        return if (refresh) PreStepDecision.RefreshSnapshot else PreStepDecision.Proceed
    }

    /**
     * 进入不可打断的 step 后阶段，把这一步的结果交给各个 [AgentHook.onStepComplete]。
     *
     * 任一 hook 要求停下就立刻返回 [StepDecision.Stop]，后面的 hook 不再执行。
     */
    private suspend fun runAfterStep(completion: StepCompletion): StepDecision {
        enterAfterStep()
        for (hook in hooks) {
            val decision = runHook(hook, "onStepComplete") { it.onStepComplete(completion) } ?: continue
            if (decision == StepDecision.Stop) return decision
        }
        return StepDecision.Continue
    }

    /**
     * 发起一次模型请求，并把 hook 的重试诉求收敛成一个最终的 [LlmResult]。
     *
     * 协议层只认 FORCE / NONE；LOCAL_FORCE / LOCAL_NONE 这类「本地约束」由 [AgentHook] 在两个位置介入：
     * [AgentHook.onLlmEvent] 在流式阶段掐断违规输出，[AgentHook.afterLlmCall] 拿到完整结果后再兜底。
     *
     * 同一 step 内的重试共用一个 attempt 计数（从 0 开始，即第几次尝试）。重试用掉的 output token
     * 也累进最终结果的 usage，否则模型越爱违规，账面上反而记得越少。
     */
    private suspend fun requestCompletion(snapshot: AgentContext.Snapshot, runId: String): LlmResult {
        var call = LlmCall(
            messages = snapshot.messages,
            system = snapshot.system,
            tools = tools.map { it.toLlmTool() },
        )
        var attempt = 0
        var outputTokens = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            for (hook in hooks) {
                call = runHook(hook, "beforeLlmCall") { it.beforeLlmCall(call, attempt) } ?: continue
            }

            val invocation = ModelRequest(chatId, id, runId, snapshot.seq, attempt, RequestPurpose.AGENT)
            val request = AgentRequest(snapshot, call, attempt)
            synchronized(lifecycleLock) {
                if (!closed) lastRequest = request
            }
            emitEvent(AgentEvent.RequestStarted(request, llm.config.model))
            val started = TimeSource.Monotonic.markNow()
            val result = try {
                var completed: LlmResult? = null
                llm.execute(call, invocation).collect { event ->
                    if (event !is LlmEvent.Completed) emitEvent(AgentEvent.RequestDelta(snapshot.seq, attempt, event))
                    for (hook in hooks) {
                        val decision = runHook(hook, "onLlmEvent") { it.onLlmEvent(call, event, attempt) } ?: continue
                        // 用异常退出 collect：这样流连同它持有的连接会被立刻取消，而不是把剩下的 token 读完。
                        if (decision is LlmEventDecision.AbortAndRetry) throw RetrySignal(decision.nextCall)
                    }
                    when (event) {
                        is LlmEvent.ToolCallDelta -> enterActing()
                        is LlmEvent.Completed -> {
                            outputTokens += event.result.usage.outputTokens
                            if (event.result.content.any { it is LlmOutputContent.ToolCall }) {
                                enterActing()
                            }
                            completed = event.result
                        }

                        else -> Unit
                    }
                }
                checkNotNull(completed) { "LLM stream finished without Completed event" }
            } catch (signal: RetrySignal) {
                emitEvent(AgentEvent.RequestRetried(snapshot.seq, attempt, aborted = true))
                call = signal.nextCall
                attempt++
                continue
            } catch (error: Exception) {
                emitEvent(AgentEvent.RequestFailed(
                    snapshot.seq, attempt, error.toString(), started.elapsedNow().inWholeMilliseconds,
                    cancelled = error is CancellationException,
                ))
                throw error
            }
            cacheUsage = cacheUsage.record(result.usage)
            emitEvent(AgentEvent.RequestCompleted(
                snapshot.seq, attempt, result, started.elapsedNow().inWholeMilliseconds, cacheUsage,
            ))
            // 默认接受：没有 hook 或 hook 全部 Accept 时直接收尾，只有显式 Retry 才回到循环顶部。
            var accepted: LlmResult = result
            var retry: LlmCall? = null
            for (hook in hooks) {
                when (val decision = runHook(hook, "afterLlmCall") { it.afterLlmCall(call, result, attempt) } ?: continue) {
                    is LlmCallDecision.Accept -> accepted = decision.result
                    is LlmCallDecision.Retry -> {
                        retry = decision.nextCall
                        break
                    }
                }
            }
            if (retry != null) {
                llm.markRetried(invocation)
                emitEvent(AgentEvent.RequestRetried(snapshot.seq, attempt, aborted = false))
                call = retry
                attempt++
                continue
            }
            return accepted.copy(usage = accepted.usage.copy(outputTokens = outputTokens))
        }
    }

    /**
     * 调用单个 hook，把异常记成日志后吞掉。
     *
     * hook 属于业务扩展，它出错不应该让整个运行失败，也不该挡住其他 hook；
     * 取消信号例外，必须原样抛出，否则打断就失效了。
     */
    private suspend inline fun <T> runHook(hook: AgentHook, stage: String, block: (AgentHook) -> T): T? = try {
        block(hook)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        recordHookError(hook, stage, error)
        logger.warn("Agent hook failed: agentId={} hook={}", id, hook::class.java.simpleName, error)
        null
    }

    private suspend fun recordHookError(hook: AgentHook, stage: String, error: Throwable) {
        val execution = currentCoroutineContext()[AgentRunContext] ?: return
        if (stage == "onLlmEvent" && !execution.failedStreamHooks.add(hook.javaClass.name)) return
        runRepository?.issue(
            id, execution.id, "hook", "${hook.javaClass.name}.$stage", ExecutionError.from(error, llm.config.apiKey),
        )
    }

    private fun notifyRunStart(errors: MutableList<Pair<AgentHook, Throwable>>) {
        for (hook in hooks) {
            runCatching { hook.onRunStart() }
                .onFailure {
                    if (it !is CancellationException) errors.add(hook to it)
                    logger.warn("onRunStart failed: agentId={} hook={}", id, hook::class.java.simpleName, it)
                }
        }
    }

    /**
     * 登记一个只读运行事件监听，返回注销句柄。
     *
     * 收到 [AgentEvent.RunEnded] 时状态已切回 IDLE、生命周期锁已释放，监听器里可以直接调 [start] / [interrupt]。
     * 监听器抛出的异常只记日志。
     */
    internal fun addEventListener(listener: (AgentEvent) -> Unit): () -> Unit {
        eventListeners.add(listener)
        return { eventListeners.remove(listener) }
    }

    internal fun emitEvent(event: AgentEvent) {
        for (listener in eventListeners) {
            runCatching { listener(event) }
                .onFailure { logger.warn("Agent event listener failed: agentId={} event={}", id, event::class.java.simpleName, it) }
        }
    }

    //endregion

    //region 工具校验与泳道调度

    private data class PreparedToolCall(
        val runId: String,
        val seq: Long,
        val index: Int,
        val call: LlmOutputContent.ToolCall,
        val tool: AgentTool,
        val arguments: JsonElement,
    )

    /**
     * 先批量校验本 step 的所有工具调用，再按 [ToolExecutionLane] 调度执行。
     *
     * [ToolExecutionLane.PRELUDE] 先按模型写出顺序全部执行完毕，再同时启动 [ToolExecutionLane.SERIAL]
     * （按写出顺序逐个执行）与 [ToolExecutionLane.PARALLEL]（并发执行）。
     * 后两组之间没有顺序保证，需要顺序的调用由模型在下一个 step 发起。
     * 最终结果仍按模型输出的原始顺序写回，保证 journal 里的 assistant/toolResult 始终配对且顺序稳定。
     */
    private data class ExecutedToolResult(
        val callId: String,
        val content: List<LlmInputContent>,
        val continuation: ToolContinuation,
    )

    private suspend fun executeTools(
        runId: String,
        seq: Long,
        calls: List<LlmOutputContent.ToolCall>,
        toolsByName: Map<String, AgentTool>,
    ): List<StepEntry.ToolResult> {
        val results = AtomicReferenceArray<ExecutedToolResult>(calls.size)
        val prelude = ArrayList<PreparedToolCall>()
        val serial = ArrayList<PreparedToolCall>()
        val parallel = ArrayList<PreparedToolCall>()

        suspend fun reject(index: Int, call: LlmOutputContent.ToolCall, message: String, cause: Throwable? = null) {
            results.set(index, errorToolResult(call.callId, message))
            runRepository?.issue(
                id, runId, "validation", call.name,
                cause?.let { ExecutionError.from(it, llm.config.apiKey) }
                    ?: ExecutionError.message("ToolValidation", message, llm.config.apiKey),
                call.callId,
            )
        }

        // 逐个校验参数并按泳道分桶
        for ((index, call) in calls.withIndex()) {
            currentCoroutineContext().ensureActive()
            val tool = toolsByName[call.name]
            if (tool == null) {
                reject(index, call, "Unknown tool: ${call.name}")
                continue
            }

            val cleanArguments = if (tool.backgroundPolicy is ToolBackgroundPolicy.Enabled && call.arguments is JsonObject) {
                JsonObject(call.arguments - "original_motivation" - "intention")
            } else {
                call.arguments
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
                reject(index, call, "Tool ${call.name} validation failed: ${error.message ?: error::class.simpleName}", error)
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
                reject(index, call, "Arguments do not match schema: ${validationErrors.joinToString("; ")}")
                continue
            }

            val prepared = PreparedToolCall(
                runId = runId,
                seq = seq,
                index = index,
                call = call,
                tool = tool,
                arguments = cleanArguments,
            )
            when (tool.lane) {
                ToolExecutionLane.PRELUDE -> prelude += prepared
                ToolExecutionLane.SERIAL -> serial += prepared
                ToolExecutionLane.PARALLEL -> parallel += prepared
            }
        }

        for (item in prelude) {
            executePrepared(item, results)
        }

        coroutineScope {
            launch {
                for (item in serial) {
                    executePrepared(item, results)
                }
            }
            for (item in parallel) {
                launch {
                    executePrepared(item, results)
                }
            }
        }

        val executed = List(calls.size) { index -> checkNotNull(results.get(index)) }
        val allDeferred = executed.all { it.continuation == ToolContinuation.DEFER }
        return executed.map { item ->
            val stillWorking = when (item.continuation) {
                ToolContinuation.CONTINUE -> true
                ToolContinuation.STOP -> false
                ToolContinuation.DEFER -> allDeferred
            }
            StepEntry.ToolResult(
                callId = item.callId,
                content = item.content,
                stillWorking = stillWorking,
            )
        }
    }

    private fun errorToolResult(callId: String, message: String): ExecutedToolResult {
        val outcome = ToolOutcome.error(message, stillWorking = true)
        return ExecutedToolResult(
            callId = callId,
            content = outcome.content,
            continuation = outcome.continuation,
        )
    }

    //endregion

    //region 单工具执行与后台转入

    private suspend fun executePrepared(
        item: PreparedToolCall,
        results: AtomicReferenceArray<ExecutedToolResult>,
    ) {
        currentCoroutineContext().ensureActive()
        val call = item.call
        val bgManager = backgroundTasks
        val bgWait = backgroundThreshold
        val limited = item.tool.lane == ToolExecutionLane.PARALLEL

        val rawOutcome = if (bgManager != null && bgWait != null && item.tool.backgroundPolicy is ToolBackgroundPolicy.Enabled) {
            if (!limited) {
                runOrBackground(item, bgManager, bgWait) { executeToolWithEvents(item) }
            } else {
                // 许可先于前台等待窗口拿到：排队等许可的时间不该算进前台窗口，否则一波并发调用会在还没开始跑时就被判定超时。
                // 许可由工具协程结束时释放，所以转后台的任务继续占住名额，直到真正跑完。
                toolCallLimiter.acquire()
                val permitReleased = AtomicBoolean(false)
                fun releasePermit() {
                    if (permitReleased.compareAndSet(false, true)) toolCallLimiter.release()
                }
                try {
                    runOrBackground(item, bgManager, bgWait) {
                        try {
                            executeToolWithEvents(item)
                        } finally {
                            releasePermit()
                        }
                    }
                } catch (error: Throwable) {
                    // 工具协程没能启动、或还没跑到 finally 就被取消时由这里归还许可；已经归还过则不会重复释放。
                    releasePermit()
                    throw error
                }
            }
        } else if (limited) {
            toolCallLimiter.withPermit { invokeTool(item) }
        } else {
            invokeTool(item)
        }

        val finalOutcome = outputLimiter.limitOutcome(call.name, rawOutcome, toolOutputMaxBytes)

        results.set(
            item.index,
            ExecutedToolResult(
                callId = call.callId,
                content = finalOutcome.content,
                continuation = finalOutcome.continuation,
            ),
        )
    }

    /**
     * 可转后台的工具走 [BackgroundTaskManager]：前台窗口内跑完直接返回结果，
     * 超时则登记为后台任务，返回 [ToolContinuation.STOP] 结果：若同 step 无其他需要继续的工具，
     * 本轮就此回到 IDLE，等待完成事件、进度心跳或新外部消息再唤醒。
     */
    private suspend fun runOrBackground(
        item: PreparedToolCall,
        manager: BackgroundTaskManager,
        foregroundWait: Duration,
        block: suspend () -> ToolOutcome,
    ): ToolOutcome {
        val policy = item.tool.backgroundPolicy
        val arguments = item.call.arguments as? JsonObject
        fun motivation(name: String): String? = (arguments?.get(name) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

        val resolvedIntention = motivation("intention")
            ?: (policy as? ToolBackgroundPolicy.Enabled)?.let { enabled ->
                runCatching { enabled.defaultIntention(item.arguments) }.getOrNull()
            }
        return when (
            val runResult = manager.runOrBackground(
                toolName = item.call.name,
                originalMotivation = motivation("original_motivation"),
                intention = resolvedIntention,
                foregroundWait = foregroundWait,
                outputMaxBytes = toolOutputMaxBytes,
                onBackgrounded = { task ->
                    emitEvent(AgentEvent.TaskStarted(item.seq, item.call.callId, task))
                },
                // 异常交给后台管理器接住：它要据此把任务标成 FAILED 而不是 COMPLETED。
                // 前台同步路径由 invokeTool 兜底成工具错误结果。
                block = block,
            )
        ) {
            is RunOrBackgroundResult.Completed -> runResult.outcome
            is RunOrBackgroundResult.Backgrounded -> formatBackgroundedOutcome(runResult)
        }
    }

    /** 执行单个工具并把业务异常兜底成工具错误结果；取消信号继续向上抛给结构化并发。 */
    private suspend fun invokeTool(item: PreparedToolCall): ToolOutcome = try {
        executeToolWithEvents(item)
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

    private suspend fun executeToolWithEvents(item: PreparedToolCall): ToolOutcome {
        val call = item.call
        emitEvent(AgentEvent.ToolCallStarted(item.seq, call))
        val started = TimeSource.Monotonic.markNow()
        val outcome = try {
            item.tool.execute(item.arguments)
        } catch (error: Exception) {
            if (error !is CancellationException) {
                runRepository?.issue(
                    id, item.runId, "tool", call.name, ExecutionError.from(error, llm.config.apiKey), call.callId,
                )
            }
            emitEvent(AgentEvent.ToolCallEnded(
                item.seq, call.callId, call.name, null, started.elapsedNow().inWholeMilliseconds,
                error.toString(), cancelled = error is CancellationException,
            ))
            throw error
        }
        if (outcome.isError && runRepository != null) {
            val text = outcome.content.filterIsInstance<LlmInputContent.Text>().firstOrNull()?.text.orEmpty()
            runRepository.issue(
                id, item.runId, "tool", call.name, ExecutionError.message("ToolError", text, llm.config.apiKey), call.callId,
            )
        }
        emitEvent(AgentEvent.ToolCallEnded(
            item.seq, call.callId, call.name, outcome, started.elapsedNow().inWholeMilliseconds,
        ))
        return outcome
    }

    private fun formatBackgroundedOutcome(result: RunOrBackgroundResult.Backgrounded): ToolOutcome {
        val text = buildString {
            append("status: running_in_background\n")
            append("task_id: ${result.taskId}\n")
            if (!result.outputPath.isNullOrBlank()) {
                append("output_file: ${result.outputPath}\n")
            }
            append(
                "message: Command is still running in the background. " +
                    "You will be resumed automatically when it finishes, or with a progress check if it goes quiet " +
                    "or runs for a long time. Use kill_task to cancel.",
            )
            if (result.liveSummary.isNotBlank()) {
                append("\n\n")
                append(result.liveSummary)
            }
        }
        return ToolOutcome.text(text = text, stillWorking = false)
    }

    //endregion

    private companion object {
        /** 单个 step 发请求前最多连续刷新快照的次数，防止压缩期间持续涌入新消息导致死循环。 */
        private const val MAX_PRE_STEP_REFRESHES = 3
    }
}

internal class AgentRunContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgentRunContext>
    val id = UUID.randomUUID().toString()
    val failedStreamHooks = mutableSetOf<String>()
}

//region 对外公开类型

/** 当前实例完成的推理请求。只有提供方上报了缓存读取量，这次输入才计入累计命中率的分母。 */
@Serializable
data class AgentCacheUsage(
    val latest: LlmUsage? = null,
    val cacheReadTokens: Long = 0,
    val measuredInputTokens: Long = 0,
) {
    fun record(usage: LlmUsage): AgentCacheUsage {
        val read = usage.cacheReadTokens ?: return copy(latest = usage)
        return AgentCacheUsage(usage, cacheReadTokens + read, measuredInputTokens + usage.inputTokens)
    }
}


/** 同一步内各次尝试共用 [snapshot]，每次交给模型的 [call] 都包含当次 hook 的改写。[attempt] 从 0 开始。 */
data class AgentRequest(
    val snapshot: AgentContext.Snapshot,
    val call: LlmCall,
    val attempt: Int,
)

/** 一次运行收尾后的结果。[assistant] 是最后一轮的 assistant 消息，出错或被打断时为 null。 */
data class RunResult(
    val assistant: LlmMessage.Assistant?,
    val reason: RunEndReason,
    /** [RunEndReason.FAILED] 时循环里抛出的异常。 */
    val error: Throwable? = null,
)

/**
 * agent 的执行状态。
 *
 * 枚举声明顺序代表推进深度（`IDLE < REASONING < ACTING < AFTER_STEP`），可直接比较大小；请保持顺序不变。
 */
enum class AgentState {
    /** 没有正在执行，可以被调度器拉起。 */
    IDLE,

    /** 正在调用模型推理，尚未收到工具调用开始，允许被打断。 */
    REASONING,

    /** 已收到工具调用开始或正在执行工具，不允许被打断。 */
    ACTING,

    /** step 已落盘，正在跑 step 后的 hook（如上下文压缩），不允许被打断；完成后回到 REASONING 或 IDLE。 */
    AFTER_STEP,
}

//endregion
