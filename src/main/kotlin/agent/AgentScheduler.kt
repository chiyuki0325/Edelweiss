package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.events.RuntimeEventArrived
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

//region 触发原因

/**
 * 一次运行的触发原因。
 *
 * 开放接口而不是 `sealed`：各业务层（聊天、子代理信箱、定时任务）在自己的包里定义子类型，
 * [AgentScheduler] 只搬运，不解释它们的含义。
 */
interface RunTrigger {
    val metadata: JsonObject get() = EMPTY_METADATA

    /** 对应条目的全局序号。无序号的显式请求始终保留。 */
    val seq: Long? get() = null

    fun toTriggerJson(): JsonObject
}

/** 后台任务结束，结果已落库并进入上下文，需要 agent 醒来看一眼。 */
data class BackgroundTaskCompleted(
    val taskId: Long,
    override val seq: Long? = null,
    override val metadata: JsonObject = EMPTY_METADATA,
) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        put("seq", seq)
        if (metadata.isNotEmpty()) put("metadata", metadata)
        put("kind", "taskCompleted")
        put("taskId", taskId)
    }
}

/**
 * 阻断调度器拉起新运行的原因。
 *
 * 会叠着用的原因定义在这里而不是业务包里：调度器的状态由各业务共享。
 */
enum class HoldReason {
    /** 离线模式：不拉起任何运行，消息照常进入上下文。 */
    OFFLINE,
}

//endregion

/**
 * 一个常驻 [Agent] 的调度器：只管启动调度，即排队、可选打断、Hold 阻断、回到空闲后自动续跑，
 * 以及记录「这一次运行为什么被拉起」。
 *
 * 调度器本身没有时间概念，不知道防抖、`typing` 或业务层的模式位。需要等待的业务逻辑（如聊天的防抖）
 * 由子类在 [canInterrupt] / [onRunStarted] / [onRunSettled] 里实现，并在 [close] 里关掉自己的计时器。
 *
 * [Agent] 保持被动：调度器拉起它，它跑完回到 [AgentState.IDLE]，结算只经由 [Agent.addEventListener]
 * 回到调度器，不靠订阅状态位（[kotlinx.coroutines.flow.StateFlow] 会合并掉瞬时运行）。
 */
open class AgentScheduler(
    protected val agent: Agent,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : AutoCloseable {
    // 所有调度状态都由这一把锁保护。子类的防抖逻辑也在这把锁里跑，
    // 保证「提交 / 打断 / 启动 / 结算」之间互斥，不会出现两处同时决定要不要 start。
    @PublishedApi
    internal val lock = ReentrantLock()

    private var pendingReasons: List<RunTrigger> = emptyList()

    /** 上一次运行被调度器自己掐断时，没来得及兑现的原因，下一次启动时并进那一轮。 */
    private var carriedOverReasons: List<RunTrigger> = emptyList()

    /** 本次运行启动时交割下来的原因；被打断时只有它们进入 [carriedOverReasons]，不与运行中到达的 [pendingReasons] 重复。 */
    private var startedRunReasons: List<RunTrigger> = emptyList()

    /** 启动本轮的全部原因。后续 step 消费触发消息时，仍可查看本轮的起因。 */
    @Volatile
    internal var runTriggers: List<RunTrigger> = emptyList()
        private set

    /** 本轮已完成 step 读到的最大外部序号；后续 step 拼尾部提示词时据此裁掉已看过的触发原因。 */
    private var stepConsumedUpToSeq: Long? = null

    /** 当前 step 尚未看过的本轮原因（含运行中到达、尚未被已完成 step 读到的待跑原因）；已启动、未结算。子类拼提示词时直接读。 */
    @Volatile
    var activeRunReasons: List<RunTrigger> = emptyList()
        private set

    private val holds: MutableSet<HoldReason> = linkedSetOf()

    /** 这一次运行是否由 [interrupt] 掐断。用来区分主动打断与 `close`、上下文用满这类外部取消。 */
    private var interruptedBySelf = false

    private var runInFlight = false

    @Volatile
    private var closed = false

    private val removeEventListener: () -> Unit = agent.addEventListener { event ->
        when (event) {
            is AgentEvent.StepCompleted -> onStepCompleted(event)
            is AgentEvent.RunEnded -> onRunEnd(event)
            else -> Unit
        }
    }

    internal data class Snapshot(
        val holds: Set<HoldReason>,
        val runInFlight: Boolean,
        val pending: List<RunTrigger>,
        val active: List<RunTrigger>,
        val carriedOver: List<RunTrigger>,
    )

    internal fun snapshot(): Snapshot = withLock {
        Snapshot(holds.toSet(), runInFlight, pendingReasons, activeRunReasons, carriedOverReasons)
    }

    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        // 后台任务结束不需要掐断正在推理的那一轮，只要空闲下来后跑一次。
        wakeOn(agent.backgroundTaskCompletions) { record ->
            BackgroundTaskCompleted(record.id, record.seq, record.metadata)
        }
        // 运行时事件（如后台任务停滞检查、未来定时提醒）已落库并进入时间线，唤醒一次让模型查看。
        wakeOn(agent.runtimeEvents) { event -> RuntimeEventArrived(event.id, event.type, event.seq, event.metadata) }
        // 子代理寄来的信已经写进持有者的收件箱，唤醒一次让它进入下一份快照。
        wakeOn(agent.arrivals) { message -> AgentMessageArrived(message.id, message.seq, message.metadata) }
    }

    //region 对外入口

    /**
     * 提交一次运行请求。[interrupt] 为 true 时允许掐断正在推理的那一轮。
     *
     * 空闲且没有被 [hold] 住就立刻启动；否则原因进待跑队列，等回到空闲且阻断解除后自动拉起。
     */
    fun requestRun(reason: RunTrigger, interrupt: Boolean = false) {
        updateState {
            if (closed) {
                logger.info("Run request ignored: agentId={} reason={} state=closed", agent.id, reason)
                return
            }
            if (isSettledLocked(reason)) {
                logger.info("Run request ignored (already settled): agentId={} reason={}", agent.id, reason)
                return
            }
            pendingReasons = pendingReasons + reason
            if (runInFlight) {
                refreshActiveRunReasonsLocked()
            }
            logger.info(
                "Run requested: agentId={} reason={} interrupt={} state={} held={} pending={}",
                agent.id, reason, interrupt, agent.state.value, holds, pendingReasons.size,
            )
            evaluateLocked(interrupt)
        }
    }

    /** 唤醒一次运行，等价于 `requestRun(reason)`：不打断正在跑的那一轮。 */
    fun wake(reason: RunTrigger) = requestRun(reason)

    /**
     * 绑定一条外部事件流，每收到一个元素就提交一次 [requestRun]。
     *
     * 订阅跑在调度器自己的作用域里，[close] 时一起取消。传进来的必须是 `replay = 0` 的热流，
     * 否则调度器重建时会把早已处理完的旧事件再唤醒一次。
     */
    fun <T> wakeOn(flow: Flow<T>, interrupt: Boolean = false, toReason: (T) -> RunTrigger): Job {
        // UNDISPATCHED：订阅必须在本方法返回前真正挂上。这是 replay = 0 的热流，
        // 异步派发会让紧随其后的元素落在「协程还没跑到 collect」的空窗里丢掉。
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            flow.collect { value -> requestRun(toReason(value), interrupt) }
        }
        withLock {
            // 与 close 赛跑时订阅晚到，自己收掉，不把协程漏在已经取消的作用域外面。
            if (closed) collecting.cancel()
        }
        return collecting
    }

    /**
     * 掐断当前正在推理的那一轮，成功返回 true。
     *
     * 只在 [AgentState.REASONING] 且此刻 [canInterrupt] 为 true 时生效。打断后不会立刻重跑，
     * 原因留在待跑队列里，由调用方决定什么时候再提交。
     */
    fun interrupt(): Boolean = withLock {
        if (closed || holds.isNotEmpty()) {
            logger.info("Interrupt rejected: agentId={} closed={} held={}", agent.id, closed, holds)
            return false
        }
        if (agent.state.value != AgentState.REASONING || !canInterrupt()) {
            logger.info(
                "Interrupt rejected: agentId={} state={} canInterrupt={}",
                agent.id, agent.state.value, canInterrupt(),
            )
            return false
        }
        if (!agent.interrupt()) {
            logger.info("Interrupt rejected: agentId={} agent refused", agent.id)
            return false
        }
        interruptedBySelf = true
        logger.info("Run interrupted: agentId={}", agent.id)
        true
    }

    /** 叠加一个阻断原因。存在任一阻断时不启动新的运行，阻断期间到达的请求照常进待跑队列。 */
    fun hold(reason: HoldReason) {
        updateState {
            if (closed || !holds.add(reason)) return
            logger.info("Scheduler held: agentId={} reason={} pending={}", agent.id, reason, pendingReasons.size)
            onHeld(reason)
            evaluateLocked()
        }
    }

    /** 解除一个阻断原因；队列非空且没有别的阻断时立刻拉起。 */
    fun release(reason: HoldReason) {
        updateState {
            if (closed || !holds.remove(reason)) return
            logger.info("Scheduler released: agentId={} reason={} pending={}", agent.id, reason, pendingReasons.size)
            onReleased(reason)
            evaluateLocked()
        }
    }

    /** 当前是否持有指定的阻断原因。 */
    fun isHeld(reason: HoldReason): Boolean = withLock { reason in holds }

    /** 当前是否存在任一阻断原因。调用方需已持锁或在子类扩展点内读取。 */
    protected val hasAnyHold: Boolean get() = holds.isNotEmpty()

    /** 调度器是否已经关闭。子类在自己的锁内逻辑里判断时不必再进锁。 */
    protected val isClosed: Boolean get() = closed

    /**
     * 关闭调度器：拒绝后续提交、注销运行结束监听、取消 [wakeOn] 建立的订阅。
     *
     * 必须在 [Agent.close] 之前调用。晚到的运行结束回调看到 [closed] 会直接丢弃，
     * 不会在 agent 已经关掉之后再拉一次。
     */
    override fun close() {
        withLock {
            if (closed) return
            closed = true
            removeEventListener()
        }
        scope.cancel()
    }

    //endregion

    //region 子类扩展点

    /** 此刻是否允许掐断当前这一轮。默认永远可以。 */
    protected open fun canInterrupt(): Boolean = true

    /**
     * [agent] 启动成功后同步调用，此时持有调度器锁且 [activeRunReasons] 已就位。
     *
     * 子类在这里收拾自己的状态：这一轮已经把上下文拉走了，不会再来第二遍。
     */
    protected open fun onRunStarted() {}

    /** 一次运行结算后、重评估下一轮之前同步调用，此时持有调度器锁。 */
    protected open fun onRunSettled(interruptedBySelf: Boolean) {}

    /** 新增一个阻断原因后同步调用，此时持有调度器锁。 */
    protected open fun onHeld(reason: HoldReason) {}

    /** 解除一个阻断原因后、重评估下一轮之前同步调用，此时持有调度器锁。 */
    protected open fun onReleased(reason: HoldReason) {}

    //endregion

    //region 调度核心

    /** 调用方持有 [lock]。 */
    private fun evaluateLocked(interrupt: Boolean = false) {
        if (closed || holds.isNotEmpty() || pendingReasons.isEmpty()) return
        if (!runInFlight && agent.state.value == AgentState.IDLE) {
            startLocked()
            return
        }
        if (interrupt && agent.state.value == AgentState.REASONING && canInterrupt()) {
            if (agent.interrupt()) interruptedBySelf = true
        }
    }

    /** 调用方持有 [lock]。原因在真正启动时才交割成本轮。 */
    private fun startLocked() {
        val reasons = carriedOverReasons + pendingReasons
        val previousStarted = startedRunReasons
        val previousActive = activeRunReasons
        val previousConsumed = stepConsumedUpToSeq
        startedRunReasons = reasons
        stepConsumedUpToSeq = null
        activeRunReasons = reasons
        if (!agent.start(reasons)) {
            logger.info("Run start rejected: agentId={} state={} reasons={}", agent.id, agent.state.value, reasons)
            startedRunReasons = previousStarted
            stepConsumedUpToSeq = previousConsumed
            activeRunReasons = previousActive
            return
        }
        logger.info("Run started: agentId={} state={} reasons={}", agent.id, agent.state.value, reasons)
        pendingReasons = emptyList()
        carriedOverReasons = emptyList()
        runTriggers = reasons
        runInFlight = true
        onRunStarted()
    }

    protected fun isSettledLocked(seq: Long) = seq <= agent.handledUpToSeq

    private fun isSettledLocked(reason: RunTrigger): Boolean =
        reason.seq?.let { isSettledLocked(it) } ?: false

    /**
     * 在调度器锁内执行一段子类逻辑。
     *
     * 子类的防抖计时器回调、`typing` 信号都从这里进锁，和提交、结算串行，
     * 不会出现「计时器正在提交」与「结算正在重评估」同时决定 start 的情况。
     */
    protected inline fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    protected inline fun <T> updateState(block: () -> T): T = withLock {
        try {
            block()
        } finally {
            if (lock.holdCount == 1) onStateChanged()
        }
    }

    protected open fun onStateChanged() {}

    private fun onStepCompleted(event: AgentEvent.StepCompleted) {
        updateState {
            if (closed || !runInFlight) return
            stepConsumedUpToSeq = maxOf(stepConsumedUpToSeq ?: Long.MIN_VALUE, event.readUpToSeq)
            // 已被本步快照读走的原因在后续 step 或打断重跑里都不应再重复触发尾部提示
            startedRunReasons = startedRunReasons.filterNot { it.isCoveredBy(event.readUpToSeq) }
            refreshActiveRunReasonsLocked()
        }
    }

    private fun refreshActiveRunReasonsLocked() {
        val consumed = stepConsumedUpToSeq
        activeRunReasons = if (consumed == null) {
            startedRunReasons + pendingReasons
        } else {
            startedRunReasons + pendingReasons.filter { reason ->
                val seq = reason.seq
                seq == null || seq > consumed
            }
        }
    }

    private fun RunTrigger.isCoveredBy(readUpToSeq: Long): Boolean =
        seq?.let { it <= readUpToSeq } ?: true

    private fun onRunEnd(event: AgentEvent.RunEnded) {
        updateState {
            if (closed || !runInFlight) return
            runInFlight = false
            runTriggers = emptyList()
            val bySelf = interruptedBySelf
            interruptedBySelf = false
            carriedOverReasons = if (bySelf) startedRunReasons else emptyList()
            startedRunReasons = emptyList()
            stepConsumedUpToSeq = null
            activeRunReasons = emptyList()
            if (event.reason == RunEndReason.COMPLETED) {
                pendingReasons = pendingReasons.filterNot(::isSettledLocked)
            }
            logger.info(
                "Run ended: agentId={} reason={} interruptedBySelf={} pending={} carriedOver={}",
                agent.id, event.reason, bySelf, pendingReasons.size, carriedOverReasons.size,
            )
            // 结算清理与能否拉起下一轮是两件事：就算此刻被 hold 住，子类也必须收到这次结算。
            onRunSettled(bySelf)
            evaluateLocked()
        }
    }

    //endregion
}
