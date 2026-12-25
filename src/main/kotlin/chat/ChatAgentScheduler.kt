package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentScheduler
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.HoldReason
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.chat.tools.FOCUS_MODE
import ink.chyk.edelweiss.config.DebounceConfig
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

//region 触发原因

/**
 * 聊天专属的触发原因。
 *
 * 一次运行被拉起时，[AgentScheduler.activeRunReasons] 里的聊天原因就是
 * 「模型为什么现在开口」，拼进尾部提示词；后台任务这类通用原因不属于这里。
 */
sealed interface ChatTrigger : RunTrigger {
    /** 收到新消息：被 @、被回复、关联频道帖，或普通发言攒够了一批。 */
    data class Message(
        val isMentioned: Boolean = false,
        val isReplied: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
        override val seq: Long? = null,
        val isReplyToOther: Boolean = false,
    ) : ChatTrigger {
        override fun toTriggerJson() = buildJsonObject {
            put("seq", seq)
            put("kind", "message")
            put("isMentioned", isMentioned)
            put("isReplied", isReplied)
            put("isReplyToOther", isReplyToOther)
            put("isAssociatedChannelPost", isAssociatedChannelPost)
        }
    }
}

//endregion

/**
 * 聊天用的调度器：[AgentScheduler] 的防抖子类，等人类把话说完再提交运行。
 *
 * 防抖状态全在子类里，计时器也只在这里，并且一律在父类锁内读写：
 * - 普通消息按 `initialDelayMs` 起等，`typing` 时按 `typingExtendMs` 顺延，整批不超过 `maxDelayMs`；
 * - 最近 [TYPING_VALIDITY_MS] 内有 `typing` 就继续等；
 * - 被 @、被回复、关联频道帖绕过防抖；
 * - 正在推理时来了普通消息，可以掐断这一轮，但掐断后先继续防抖，等人类说完再重跑。
 *
 * 无论这一轮是谁拉起的，[onRunStarted] 都会把已经随 `snapshot()` 进入本轮的消息所对应的防抖等待收掉；
 * 整批的 `maxDelayMs` 上限会跨过被掐断的运行，只在未被掐断的结算后清空。
 */
class ChatAgentScheduler(
    agent: Agent,
    private val debounce: DebounceConfig = DebounceConfig(),
    private val interruptInFlight: Boolean = true,
    /** 防抖等待状态变化时回调；调用方持有调度器锁，回调必须立即返回。 */
    private val onDebounceStateChange: (Boolean) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) : AgentScheduler(agent) {
    // 以下字段只在 withLock 内读写。
    private var debounceWaiting = false
    private var batchDeadlineMs: Long? = null
    private var extendNextWait = false
    private var lastTypingAtMs = 0L
    private var timer: Job? = null

    /** 当前这一次等待的起止时间。输入信号续期后会更新，结束时间最多到整批消息的上限。 */
    @Serializable
    internal data class DebounceWindow(val startMs: Long, val endMs: Long)

    @Volatile
    internal var debounceWindow: DebounceWindow? = null
        private set

    /**
     * 定时器代际。协程在 `delay` 结束后可能已经不再持有当前代际（被取消、或被新定时器取代），
     * 进锁后要校验，否则会把别人排好的新定时器当成自己的处理掉。
     */
    private var timerGeneration = 0L

    /**
     * 上一轮在哪个 step 之后被掐断。
     *
     * 工具循环还没走完就被打断时记下来；只要这一轮的 `lastCompletedStepId` 还停在这个 step，
     * 尾部提示词就告诉模型「上一轮的工具循环被打断了」。正常结束后清空。
     */
    private var interruptedAfterStepId: Long? = null

    /** 计时器自己跑在父类作用域里，[close] 时先取消计时器再取消作用域。 */
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * 防抖里已经攒着、但还没交给调度器的普通消息。
     *
     * 后台任务提前拉起 agent 时，这些消息也已经进了 `snapshot()`，[onRunStarted] 会把它们收掉；
     * 运行期间到达、未打断本轮的普通消息，在 [onRunSettled] 时按 [pendingDebounce] 的序号对照已结算水位，
     * 已被本轮后续 step 读掉的不再续排防抖。
     */
    private var pendingDebounce: ChatTrigger.Message? = null

    //region 聊天入口

    /**
     * 收到一条值得回复的消息。[trigger] 带着「被 @ / 被回复 / 关联频道帖」这些标记，供尾部提示词使用。
     *
     * 即时消息绕过防抖直接提交；普通消息先攒批。正在推理时交给父类按 [interruptInFlight] 决定掐不掐断，
     * 掐断后仍然继续防抖。
     */
    fun onMessage(trigger: ChatTrigger.Message = ChatTrigger.Message()): Unit = updateState {
        if (isClosed) return@updateState
        logger.info(
            "Scheduler message: agentId={} mentioned={} replied={} associatedChannelPost={} state={} offline={}",
            agent.id, trigger.isMentioned, trigger.isReplied, trigger.isAssociatedChannelPost,
            agent.state.value, isHeld(HoldReason.OFFLINE),
        )
        if (trigger.seq != null && isSettledLocked(trigger.seq)) {
            logger.info("Scheduler message ignored (already settled): agentId={} seq={}", agent.id, trigger.seq)
            return@updateState
        }
        val immediate = trigger.isMentioned || trigger.isReplied || trigger.isAssociatedChannelPost
        val batch = pendingDebounce?.let { pending ->
            trigger.copy(
                seq = listOfNotNull(pending.seq, trigger.seq).maxOrNull(),
                isReplyToOther = pending.isReplyToOther || trigger.isReplyToOther,
            )
        } ?: trigger
        cancelTimer()
        if (immediate) {
            pendingDebounce = null
            stopWaitingLocked()
            requestRun(batch, interrupt = interruptInFlight)
            return@updateState
        }
        pendingDebounce = batch
        val nowMs = now()
        // 批次从第一条普通消息开始计时，之后无论是中断还是延后，都不能超过 maxDelayMs。
        val deadlineMs = batchDeadlineMs ?: (nowMs + debounce.maxDelayMs).also { batchDeadlineMs = it }
        if (agent.state.value > AgentState.IDLE) {
            // 正在运行：只考虑掐断，不提交运行请求。这一轮的消息已经在上下文里，
            // 提交请求会让它在结算时立刻重跑，把防抖整个跳过。
            // 不打断时（ACTING / focus / 已过批次上限）什么都不做，结算后由 onRunSettled 续上防抖。
            if (interruptInFlight && nowMs < deadlineMs) interrupt()
        } else {
            scheduleWaitLocked(extend = extendNextWait || debounceWaiting)
        }
    }

    /** 收到正在输入信号。只延长等待窗口，不单独拉起运行。 */
    fun onTyping(userId: String? = null): Unit = updateState {
        if (isClosed) return@updateState
        if (userId != null && userId in debounce.typingExemptUsers) return@updateState
        lastTypingAtMs = now()
        if (batchDeadlineMs != null || timer != null) scheduleWaitLocked(extend = true)
    }

    //endregion

    //region 扩展点实现

    /** focus 模式下不再掐断：那一轮正在按计划埋头做事。 */
    override fun canInterrupt(): Boolean = agent.tempStates[FOCUS_MODE] != true

    /**
     * 这一轮启动时，把已经随 `snapshot()` 进入本轮的消息所对应的防抖态收掉。
     *
     * 消息是否真的进了上下文由聊天层保证：入站事件先投影、再进调度器，
     * 所以这里看到的攒批消息一定已经在时间线里。不打乱 [`activeRunReasons`]：
     * 聊天原因只在这一轮本来就由聊天消息拉起时才存在。
     */
    override fun onRunStarted() {
        if (pendingDebounce != null) {
            pendingDebounce = null
            stopWaitingLocked()
        }
    }

    override fun onRunSettled(interruptedBySelf: Boolean) {
        if (interruptedBySelf) {
            // 工具循环还没走完就被打断：留给下一轮的尾部提示词。
            interruptedAfterStepId = if (agent.hasUnfinishedToolLoop) agent.lastCompletedStepId else null
            // 被自己掐断的那批还没兑现完：保留下限 deadline，下一次等待直接按 typingExtendMs 走。
            extendNextWait = true
            if (timer == null && batchDeadlineMs != null && agent.state.value == AgentState.IDLE) {
                scheduleWaitLocked(extend = true)
            }
        } else {
            interruptedAfterStepId = null
            clearBatch()
            val seq = pendingDebounce?.seq
            if (seq != null && isSettledLocked(seq)) {
                pendingDebounce = null
            }
            // 防抖状态在运行期间被暂停过（例如运行时来的消息未被本轮读完），这里续上。
            if (pendingDebounce != null && agent.state.value == AgentState.IDLE) scheduleWaitLocked(extend = true)
        }
    }

    /** 当前这次运行是否接在一个被掐断的工具循环后面，供尾部提示词使用。 */
    fun isInterruptedAfterStep(): Boolean = withLock {
        val stepId = interruptedAfterStepId
        stepId != null && agent.lastCompletedStepId == stepId
    }

    override fun onHeld(reason: HoldReason) {
        // 只要进入任一阻断就撤掉待命中的防抖定时器；批次状态留着，解除后再续上。
        cancelTimer()
        setDebounceWaiting(false)
        if (reason == HoldReason.OFFLINE && runTriggers.any { it is ChatTrigger.Message }) {
            agent.interrupt()
        }
    }

    override fun onReleased(reason: HoldReason) {
        // 全部阻断都解除后，把阻断期间攒下的普通消息重新接回防抖。
        if (!hasAnyHold && pendingDebounce != null && agent.state.value == AgentState.IDLE && timer == null) {
            scheduleWaitLocked(extend = true)
        }
    }

    override fun close() {
        withLock {
            cancelTimer()
            setDebounceWaiting(false)
        }
        timerScope.cancel()
        super.close()
    }

    //endregion

    //region 防抖计时

    /** 排下一次判断，调用方持有锁。 */
    private fun scheduleWaitLocked(extend: Boolean) {
        if (isClosed || hasAnyHold || agent.state.value > AgentState.IDLE) {
            logger.info(
                "Debounce wait skipped: agentId={} closed={} held={} state={}",
                agent.id, isClosed, hasAnyHold, agent.state.value,
            )
            setDebounceWaiting(false)
            return
        }
        val nowMs = now()
        val deadlineMs = batchDeadlineMs ?: (nowMs + debounce.maxDelayMs)
        val preferred = if (extend || debounceWaiting) debounce.typingExtendMs else debounce.initialDelayMs
        val delayMs = minOf(preferred, maxOf(0, deadlineMs - nowMs))
        logger.info(
            "Debounce wait scheduled: agentId={} delayMs={} deadlineInMs={} extend={}",
            agent.id, delayMs, deadlineMs - nowMs, extend || debounceWaiting,
        )
        batchDeadlineMs = deadlineMs
        setDebounceWaiting(true)
        extendNextWait = false
        cancelTimer()
        debounceWindow = DebounceWindow(nowMs, nowMs + delayMs)
        val generation = ++timerGeneration
        timer = timerScope.launch {
            delay(delayMs.milliseconds)
            onTimer(generation)
        }
    }

    private fun onTimer(generation: Long): Unit = updateState {
        if (isClosed || generation != timerGeneration) return@updateState
        timer = null
        debounceWindow = null
        if (hasAnyHold || agent.state.value > AgentState.IDLE) return@updateState
        val nowMs = now()
        val deadlineMs = batchDeadlineMs ?: (nowMs + debounce.maxDelayMs)
        val typingIsRecent = nowMs - lastTypingAtMs < TYPING_VALIDITY_MS
        if (typingIsRecent && nowMs < deadlineMs) {
            logger.info("Debounce timer extended by typing: agentId={} deadlineInMs={}", agent.id, deadlineMs - nowMs)
            scheduleWaitLocked(extend = true)
            return@updateState
        }
        logger.info("Debounce timer fired: agentId={} requesting run", agent.id)
        val batched = pendingDebounce ?: ChatTrigger.Message()
        pendingDebounce = null
        stopWaitingLocked()
        requestRun(batched)
    }

    /**
     * 收掉当前等待，但保留 `batchDeadlineMs`。
     *
     * 批次上限只在整批正常结算后清空；等待被运行启动或强制提交打断时，
     * 这批消息还没结束，后续再被打断要沿用最初的上限。
     */
    private fun stopWaitingLocked() {
        cancelTimer()
        setDebounceWaiting(false)
    }

    private fun clearBatch() {
        batchDeadlineMs = null
        setDebounceWaiting(false)
        extendNextWait = false
    }

    private fun setDebounceWaiting(waiting: Boolean) {
        if (debounceWaiting == waiting) return
        debounceWaiting = waiting
        onDebounceStateChange(waiting)
    }

    private fun cancelTimer() {
        timer?.cancel()
        timer = null
        debounceWindow = null
        // 让已经在途、正准备进锁的旧协程看到自己已经作废。
        timerGeneration++
    }

    //endregion

    internal data class ChatSnapshot(
        val scheduler: Snapshot,
        val debounceWaiting: Boolean,
        val debounceWindow: DebounceWindow?,
        val runTriggers: List<RunTrigger>,
        val batchDeadlineMs: Long?,
        val pendingDebounceSeq: Long?,
        val interruptedAfterStep: Boolean,
    )

    private val stateChanges = MutableStateFlow<ChatSnapshot?>(null)
    internal val changes = stateChanges.filterNotNull()

    override fun onStateChanged() {
        if (stateChanges.subscriptionCount.value > 0) stateChanges.value = chatSnapshot()
    }

    internal fun chatSnapshot(): ChatSnapshot = withLock {
        ChatSnapshot(
            snapshot(), debounceWaiting, debounceWindow, runTriggers, batchDeadlineMs,
            pendingDebounce?.seq, isInterruptedAfterStep(),
        )
    }

    fun goOffline() = hold(HoldReason.OFFLINE)

    /** 回到在线：解除离线阻断后立刻重新评估。 */
    fun goOnline() = release(HoldReason.OFFLINE)

    val isOffline: Boolean get() = isHeld(HoldReason.OFFLINE)

    private companion object {
        /**
         * typing 在这段时间内仍算「正在输入」。6000ms 的来源是 tg 一次 typing 事件间隔大约 5s，
         * 留 1s 跨 DC 同步延迟。
         */
        const val TYPING_VALIDITY_MS = 6_000L
    }
}
