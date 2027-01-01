package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.RunOrBackgroundResult
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.session.RequestSnapshot
import ink.chyk.edelweiss.agent.session.SessionRequests
import ink.chyk.edelweiss.agent.session.ItemRenderer
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.agent.tool.ToolPreparation
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.llm.ModelRequest
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.llm.RetrySignal
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.functionCall
import ink.chyk.edelweiss.util.ExecutionError
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import kotlinx.serialization.json.encodeToJsonElement
import org.slf4j.LoggerFactory

class AgentLoop(
    val id: String,
    private val session: Session,
    systemPrompt: String,
    observe: ObservationSource? = null,
    itemRenderer: ItemRenderer? = null,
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
    private val inputLimit: Long = llm.config.contextWindowTokens,
    private val trailingPrompt: ((List<RunTrigger>, Instant) -> String)? = null,
) : AutoCloseable {
    private val toolCallLimiter: Semaphore
    internal val sources = ObservationSources().apply { if (observe != null) mount("primary", observe) }
    internal val requests = SessionRequests(
        session, llm.config.model, systemPrompt, tools.map { it.toLlmTool() }, itemRenderer,
    )

    init {
        require(session.agentId == id) {
            "Session belongs to ${session.agentId}, expected $id"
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
    private var afterRun: (() -> Unit)? = null

    internal fun closeAfterRun(close: () -> Unit) {
        synchronized(lifecycleLock) {
            closing = true
            if (run != null) {
                afterRun = close
                return
            }
        }
        close()
    }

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

    internal fun startScheduled(reasons: List<RunTrigger>, next: (List<RunTrigger>) -> List<RunTrigger>) =
        startInternal(reasons, next) != null

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 返回最后一轮的模型输出。
     * 运行出错或被打断时 [RunResult.output] 为 null，结束原因写在 [RunResult.reason] 里。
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
     * [AgentState.IDLE] 时直接失败并返回 false。状态回到 IDLE 仍由执行协程自己完成。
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
            requests.clear()
        }
    }

    //endregion

    //region 协程启动与状态切换

    private data class ActiveRun(
        val job: Job,
        val completion: CompletableDeferred<RunResult>,
    )

    // 写所有synchronized(同一个对象)的代码块都会被强制顺序执行，防止并发启动/关闭/打断导致状态混乱。

    private fun startInternal(
        reasons: List<RunTrigger> = emptyList(),
        next: (List<RunTrigger>) -> List<RunTrigger> = { it },
    ): ActiveRun? = synchronized(lifecycleLock) {
        if (closed || closing) return null
        if (!_state.compareAndSet(AgentState.IDLE, AgentState.REASONING)) return null
        logger.info("Agent state: agentId={} {} -> {}", id, AgentState.IDLE, AgentState.REASONING)
        tempStates.clear()
        lastActiveAt = clock.now()
        val completion = CompletableDeferred<RunResult>()
        val lastResult = AtomicReference<RunResult?>(null) // 暂存本次运行的收尾结果
        val execution = AgentRunContext(reasons, next)
        val startedAt = lastActiveAt
        val startErrors = mutableListOf<Pair<AgentHook, Throwable>>()
        val job = scope.launch(execution, start = CoroutineStart.LAZY) {
            try {
                runRepository?.begin(execution.id, id, chatId, startedAt, reasons)
                for ((hook, error) in startErrors) recordHookError(hook, "onRunStart", error)
                emitEvent(AgentEvent.RunStarted(reasons, execution.id))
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
            val close = synchronized(lifecycleLock) {
                if (run === job) run = null
                lastActiveAt = clock.now()
                val previous = _state.value
                _state.value = AgentState.IDLE
                if (previous != AgentState.IDLE) {
                    logger.info("Agent state: agentId={} {} -> {}", id, previous, AgentState.IDLE)
                }
                afterRun.also { afterRun = null }
            }
            val loopResult = lastResult.get()
            val result = when {
                loopResult != null -> loopResult
                job.isCancelled -> RunResult(null, RunEndReason.INTERRUPTED)
                else -> RunResult(null, RunEndReason.FAILED)
            }
            // 锁已经释放，监听器里可以直接调 start() / interrupt()。
            emitEvent(AgentEvent.RunEnded(result.reason, result.error?.toString(), execution.id))
            try {
                close?.invoke()
            } finally {
                completion.complete(result)
            }
        }
        run = job
        notifyRunStart(reasons, startErrors)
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

    //endregion

    //region 主执行循环与模型调用

    /** 执行一轮并调用收尾钩子；正常收尾、跑满步数和循环异常都经过这里，取消不经过。 */
    private suspend fun runToResult(): RunResult {
        val result = try {
            runLoop()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error("Agent loop failed: agentId={}", id, error)
            RunResult(null, RunEndReason.FAILED, error)
        }
        for (hook in hooks) {
            runHook(hook, "onRunEnd") { it.onRunEnd(result) }
        }
        return result
    }

    private suspend fun runLoop(): RunResult {
        val execution = checkNotNull(currentCoroutineContext()[AgentRunContext])
        val runId = execution.id
        var reasons = execution.reasons
        val toolsByName = tools.associateBy { it.name }
        val pending = session.context(llm.config.model).unfinishedCalls()
        if (pending.isNotEmpty()) {
            enterActing()
            currentCoroutineContext().ensureActive()
            executeTools(runId, 0, pending, toolsByName, recovering = true)
        }

        var step = 0
        while (true) {
            step++
            enterReasoning()
            currentCoroutineContext().ensureActive()
            for (hook in hooks) hook.onStepStart(reasons)
            sources.observe(session)
            execution.trailingPrompt = trailingPrompt?.invoke(reasons, clock.now())
            for (hook in hooks) {
                if (hook.afterObserve(session) == ObserveDecision.STOP) return RunResult(null, RunEndReason.STOPPED)
            }
            val seq = step.toLong()
            val prepared = requests.snapshot(execution.trailingPrompt)
            val result = requestCompletion(seq, runId, prepared)
            val more = if (result != null) {
                val calls = result.output.mapNotNull { it.functionCall() }
                require(calls.all { it.callId.isNotBlank() } && calls.distinctBy { it.callId }.size == calls.size) {
                    "Expected a distinct non-empty call_id for each function call"
                }
                enterActing()
                currentCoroutineContext().ensureActive()
                val saved = session.appendOutput(llm.config.model, result.output)
                requests.recordUsage(prepared, saved, result.usage)
                if (calls.isEmpty()) emptyList() else executeTools(runId, seq, calls, toolsByName)
            } else emptyList()

            reasons = if (step < maxSteps) execution.next(more) else emptyList()
            emitEvent(AgentEvent.StepCompleted(step, reasons.isNotEmpty(), discarded = result == null))
            if (reasons.isEmpty()) {
                val end = if (more.isNotEmpty()) RunEndReason.MAX_STEPS else RunEndReason.COMPLETED
                return RunResult(result?.output, end)
            }
        }
    }

    private data class AcceptedOutput(val output: List<JsonObject>, val usage: LlmUsage?)

    private suspend fun requestCompletion(seq: Long, runId: String, prepared: RequestSnapshot): AcceptedOutput? {
        var call = prepared.call
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            for (hook in hooks) {
                call = runHook(hook, "beforeLlmCall") { it.beforeLlmCall(call, attempt) } ?: continue
            }

            val tokens = if (call == prepared.call) prepared.tokens else TokenEstimator.estimateCall(call)
            check(tokens <= inputLimit) { "Estimated input of $tokens tokens exceeds the $inputLimit token budget" }
            val invocation = ModelRequest(chatId, id, runId, seq, attempt, RequestPurpose.AGENT)
            val request = AgentRequest(seq, call, attempt)
            synchronized(lifecycleLock) {
                if (!closed) lastRequest = request
            }
            emitEvent(AgentEvent.RequestStarted(request, llm.config.model))
            val started = TimeSource.Monotonic.markNow()
            val result = try {
                var completed: LlmResult? = null
                llm.execute(call, invocation).collect { event ->
                    if (event !is LlmEvent.Completed) emitEvent(AgentEvent.RequestDelta(seq, attempt, event))
                    for (hook in hooks) {
                        val decision = runHook(hook, "onLlmEvent") { it.onLlmEvent(call, event, attempt) } ?: continue
                        // 用异常退出 collect：这样流连同它持有的连接会被立刻取消，而不是把剩下的 token 读完。
                        if (decision is LlmEventDecision.AbortAndRetry) throw RetrySignal(decision.nextCall)
                    }
                    if (event is LlmEvent.Completed) completed = event.result
                }
                checkNotNull(completed) { "LLM stream finished without Completed event" }
            } catch (signal: RetrySignal) {
                emitEvent(AgentEvent.RequestRetried(runId, seq, attempt, aborted = true))
                call = signal.nextCall
                attempt++
                continue
            } catch (error: Exception) {
                emitEvent(AgentEvent.RequestFailed(
                    seq, attempt, error.toString(), started.elapsedNow().inWholeMilliseconds,
                    cancelled = error is CancellationException,
                ))
                throw error
            }
            cacheUsage = cacheUsage.record(result.usage)
            emitEvent(AgentEvent.RequestCompleted(
                seq, attempt, result, started.elapsedNow().inWholeMilliseconds, cacheUsage,
            ))
            // 默认接受：没有 hook 或 hook 全部 Accept 时直接收尾，只有显式 Retry 才回到循环顶部。
            var accepted: LlmResult = result
            var retry: LlmCall? = null
            for (hook in hooks) {
                when (val decision = runHook(hook, "afterLlmCall") { it.afterLlmCall(call, result, attempt) } ?: continue) {
                    is LlmCallDecision.Accept -> accepted = decision.result
                    LlmCallDecision.Discard -> return null
                    is LlmCallDecision.Retry -> {
                        retry = decision.nextCall
                        break
                    }
                }
            }
            if (retry != null) {
                llm.markRetried(invocation)
                emitEvent(AgentEvent.RequestRetried(runId, seq, attempt, aborted = false))
                call = retry
                attempt++
                continue
            }
            // 每次尝试都单独记账，只有与落盘历史一致的那次用量可用于下一步。
            val usage = result.usage.takeIf { call == prepared.call && accepted.output == result.output }
            return AcceptedOutput(accepted.output, usage)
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

    private fun notifyRunStart(reasons: List<RunTrigger>, errors: MutableList<Pair<AgentHook, Throwable>>) {
        for (hook in hooks) {
            runCatching { hook.onRunStart(reasons) }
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
        val call: ResponseItem.FunctionCall,
        val tool: AgentTool,
        val arguments: JsonElement,
        val metadata: JsonObject,
    )

    /**
     * 先批量校验本 step 的所有工具调用，再按 [ToolExecutionLane] 调度执行。
     *
     * 同时启动 [ToolExecutionLane.SERIAL]（按写出顺序逐个执行）与 [ToolExecutionLane.PARALLEL]（并发执行）。
     * 两组之间没有顺序保证，需要顺序的调用由模型在下一个 step 发起。
     */
    private suspend fun executeTools(
        runId: String,
        seq: Long,
        calls: List<ResponseItem.FunctionCall>,
        toolsByName: Map<String, AgentTool>,
        recovering: Boolean = false,
    ): List<ToolContinuation> {
        val more = ConcurrentHashMap.newKeySet<String>()
        val batch = ArrayList<PreparedToolCall>(calls.size)

        suspend fun reject(call: ResponseItem.FunctionCall, message: String, cause: Throwable? = null) {
            appendResult(call, ToolOutcome.error(message))
            more.add(call.callId)
            runRepository?.issue(
                id, runId, "validation", call.name,
                cause?.let { ExecutionError.from(it, llm.config.apiKey) }
                    ?: ExecutionError.message("ToolValidation", message, llm.config.apiKey),
                call.callId,
            )
        }

        // 按模型写出顺序准备本步调用
        for (call in calls) {
            currentCoroutineContext().ensureActive()
            val tool = toolsByName[call.name]
            if (tool == null) {
                reject(call, "Unknown tool: ${call.name}")
                continue
            }

            if (recovering && tool.recoveryPolicy == ToolRecoveryPolicy.FAIL_ON_RECOVERY) {
                appendResult(call, ToolOutcome.error(
                    "The previous run was interrupted. It is unknown whether ${call.name} took effect. It was not retried.",
                ))
                continue
            }

            val preparation = try {
                tool.prepare(LlmJson.parseToJsonElement(call.arguments))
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
                reject(call, "Tool ${call.name} validation failed: ${error.message ?: error::class.simpleName}", error)
                continue
            }

            when (preparation) {
                is ToolPreparation.Rejected -> {
                    reject(call, "Arguments do not match schema: ${preparation.errors.joinToString("; ")}")
                }
                is ToolPreparation.Ready -> batch += PreparedToolCall(
                    runId = runId,
                    seq = seq,
                    call = call,
                    tool = tool,
                    arguments = preparation.arguments,
                    metadata = preparation.metadata,
                )
            }
        }

        if (batch.isNotEmpty()) {
            val ready = batch.map { ValidatedToolCall(it.call, it.metadata) }
            for (hook in hooks) runHook(hook, "beforeTools") { it.beforeTools(ready) }
        }

        suspend fun execute(item: PreparedToolCall) {
            val outcome = executePrepared(item)
            appendResult(item.call, outcome)
            if (outcome.stillWorking) more.add(item.call.callId)
        }

        val (serial, parallel) = batch.partition { it.tool.lane == ToolExecutionLane.SERIAL }
        coroutineScope {
            val tasks = buildList {
                if (serial.isNotEmpty()) add(async { for (item in serial) execute(item) })
                for (item in parallel) add(async { execute(item) })
            }
            tasks.awaitAll()
        }

        return calls.filter { it.callId in more }.map { ToolContinuation(it.name, it.callId) }
    }

    private suspend fun appendResult(call: ResponseItem.FunctionCall, outcome: ToolOutcome) {
        val text = outcome.content.singleOrNull() as? LlmInputContent.Text
        val output = if (text != null) JsonPrimitive(text.text) else {
            val blocks = outcome.content.map<LlmInputContent, ContentItem> {
                when (it) {
                    is LlmInputContent.Text -> ContentItem.InputText(it.text)
                    is LlmInputContent.Image -> ContentItem.InputImage(it.url, detail = it.detail?.name?.lowercase())
                }
            }
            LlmJson.encodeToJsonElement(blocks)
        }
        session.append(ModelItem.of(ResponseItem.FunctionCallOutput(call.callId, output)))
    }

    //endregion

    //region 单工具执行与后台转入

    private suspend fun executePrepared(item: PreparedToolCall): ToolOutcome {
        currentCoroutineContext().ensureActive()
        val call = item.call
        val bgManager = backgroundTasks
        val bgWait = backgroundThreshold
        val limited = item.tool.lane == ToolExecutionLane.PARALLEL

        val rawOutcome = if (bgManager != null && bgWait != null && item.tool.backgroundable) {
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

        return outputLimiter.limitOutcome(call.name, rawOutcome, toolOutputMaxBytes)
    }

    /**
     * 可转后台的工具走 [BackgroundTaskManager]：前台窗口内跑完直接返回结果，
     * 超时则登记为后台任务，返回 stillWorking=false：若同 step 无其他需要继续的工具，
     * 本轮就此回到 IDLE，等待完成事件、进度心跳或新外部消息再唤醒。
     */
    private suspend fun runOrBackground(
        item: PreparedToolCall,
        manager: BackgroundTaskManager,
        foregroundWait: Duration,
        block: suspend () -> ToolOutcome,
    ): ToolOutcome {
        return when (
            val runResult = manager.runOrBackground(
                toolName = item.call.name,
                metadata = item.metadata,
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
            item.tool.execute(item.arguments, item.metadata)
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

}

internal class AgentRunContext(
    val reasons: List<RunTrigger>,
    val next: (List<RunTrigger>) -> List<RunTrigger>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgentRunContext>
    val id = UUID.randomUUID().toString()
    var trailingPrompt: String? = null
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

data class AgentRequest(
    val seq: Long,
    val call: LlmCall,
    val attempt: Int,
)

/** 一次运行收尾后的结果。[output] 是最后一轮的原生输出条目，出错或被打断时为 null。 */
data class RunResult(
    val output: List<JsonObject>?,
    val reason: RunEndReason,
    /** [RunEndReason.FAILED] 时循环里抛出的异常。 */
    val error: Throwable? = null,
)

/**
 * agent 的执行状态。
 *
 * 枚举声明顺序代表推进深度（`IDLE < REASONING < ACTING`），可直接比较大小；请保持顺序不变。
 */
enum class AgentState {
    /** 没有正在执行，可以被调度器拉起。 */
    IDLE,

    /** 正在推理，尚未接受模型输出，允许被打断。 */
    REASONING,

    /** 正在提交模型输出或执行工具，不允许被打断。 */
    ACTING,
}

//endregion
