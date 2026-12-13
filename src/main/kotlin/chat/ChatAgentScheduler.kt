package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.config.DebounceConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * 触发一次调度判断的事件，分为两层：
 * - 第一层（子类型）表达动作语义（拉起/重评估、摁死、放开）；
 * - 第二层（reason）保留具体业务来源，便于日志与可观测性追踪。
 */
sealed interface SchedulingCause {
    /** 拉起 / 重评估：按防抖或即时策略决定是否启动。 */
    data class Trigger(val reason: TriggerReason) : SchedulingCause

    /** 摁死：叠加一个阻断原因，撤掉待命计时器并禁止拉起。 */
    data class Hold(val reason: HoldReason) : SchedulingCause

    /** 放开：移除一个阻断原因；全部解除后恢复正常评估。 */
    data class Release(val reason: HoldReason) : SchedulingCause
}

/** 触发拉起或重评估的具体来源。 */
enum class TriggerReason {
    /** 上下文因为新消息更新。 */
    CONTEXT_UPDATED,

    /** 对方正在输入，按 typingExtendMs 顺延等待。 */
    TYPING,

    /** 防抖计时器到期，只负责把调度器叫醒。 */
    TIMER,

    /** agent 一次运行结束，状态回到 Idle。 */
    AGENT_SETTLED,

    /** 工具、子代理等内部事件显式要求启动，绕过防抖。 */
    WAKE,
}

/**
 * 阻断调度器拉起 agent 的原因；可同时叠加多种，全部释放后才恢复调度。
 *
 * 目前没有具体原因：上下文压缩已经下沉到 [Agent] 内部（`COMPACTING` 运行态），不再需要
 * 调度器 hold；有外部阻断需求时在这里补具体枚举项。（TODO: 可观测性）
 */
enum class HoldReason

sealed interface SchedulingDecision {
    /** 当前没有动作；已经排好的计时器需要撤掉。 */
    data object Idle : SchedulingDecision

    /** 还在退避窗口内，约定下一次判断的时间。 */
    data class Wait(val delayMs: Long, val deadlineMs: Long) : SchedulingDecision

    /** 当前这次运行需要收尾，随后由新状态重新判断。 */
    data object Interrupt : SchedulingDecision

    /** 当前快照可以启动一次运行。 */
    data object Start : SchedulingDecision
}

/**
 * 这是调度器每次评估的输入。
 * 设计目的是 避免调度器直接依赖 agent。
 *
 * hasPendingInput 目前由调用方在上下文更新时置位，启动一次运行后清掉；接入事件游标后应改为
 * 比较“已处理到的位置”和上下文最新位置，避免把编辑、反应等不触发回复的事件也算进来。
 */
data class SchedulingSnapshot(
    val agentState: AgentState,
    val hasPendingInput: Boolean,
    val hasPendingImmediate: Boolean,
    /** 内部事件（如后台任务完成）要求绕过防抖启动；不触发推理期打断，并在运行/hold 期间持久保留。 */
    val hasPendingWake: Boolean = false,
    val debounceWaiting: Boolean,
    val batchDeadlineMs: Long?,
    val extendNextWait: Boolean,
    val lastTypingAtMs: Long,
    val holds: Set<HoldReason> = emptySet(),
    val inFocus: Boolean = false,
)

/**
 * typing 在这段时间内仍算“正在输入”，可以继续延长等待。
 * 6000ms 的来源是 tg 一次 typing 事件间隔大约 5s，留 1s 跨 DC 同步延迟。
 */
private const val TYPING_VALIDITY_MS = 6_000L

/**
 * 进行调度判断。
 * 到达这里时外部状态已经收拢成一个快照（[SchedulingSnapshot]），不再依赖 agent 内部状态。
 *
 * 判断顺序：
 * - 正在运行（[AgentState.REASONING] / [AgentState.ACTING]）：只在 REASONING、未处于 focus 模式、
 *   有新输入、允许中断且未到批次上限时中断；ACTING 或 focus 期间不打断，其余情况等本次运行自己结束。
 * - 没有待处理输入：空闲。
 * - 即时触发（@mention / 回复自己 / 关联频道帖）：绕过防抖直接启动。
 * - 到达批次 deadline：启动。
 * - Timer 到期且最近没有 typing：启动。
 * - 其余情况继续等待，普通等待用 initialDelayMs，已经在等或由 typing 触发时用 typingExtendMs，
 *   并且都不能超过批次 deadline。
 */
fun evaluateScheduling(
    snapshot: SchedulingSnapshot,
    cause: SchedulingCause,
    nowMs: Long,
    debounce: DebounceConfig = DebounceConfig(),
    interruptInFlight: Boolean = true,
): SchedulingDecision {
    val deadlineMs = snapshot.batchDeadlineMs ?: (nowMs + debounce.maxDelayMs)
    val deadlineExpired = nowMs >= deadlineMs

    if (snapshot.holds.isNotEmpty()) return SchedulingDecision.Idle

    if (snapshot.agentState > AgentState.IDLE) {
        if (
            interruptInFlight &&
            !snapshot.inFocus &&
            snapshot.agentState == AgentState.REASONING &&
            snapshot.hasPendingInput &&
            !deadlineExpired
        ) {
            return SchedulingDecision.Interrupt
        }
        return SchedulingDecision.Idle
    }

    val triggerReason = (cause as? SchedulingCause.Trigger)?.reason
    if (snapshot.hasPendingWake || triggerReason == TriggerReason.WAKE) return SchedulingDecision.Start
    if (!snapshot.hasPendingInput) return SchedulingDecision.Idle
    if (snapshot.hasPendingImmediate) return SchedulingDecision.Start
    if (deadlineExpired) return SchedulingDecision.Start

    val typingIsRecent = nowMs - snapshot.lastTypingAtMs < TYPING_VALIDITY_MS
    if (triggerReason == TriggerReason.TIMER && !typingIsRecent) return SchedulingDecision.Start

    val preferredDelayMs =
        if (snapshot.debounceWaiting || snapshot.extendNextWait || triggerReason == TriggerReason.TYPING) {
            debounce.typingExtendMs
        } else {
            debounce.initialDelayMs
        }

    return SchedulingDecision.Wait(
        delayMs = minOf(preferredDelayMs, maxOf(0, deadlineMs - nowMs)),
        deadlineMs = deadlineMs,
    )
}

/** 一个 agent 对应的调度状态；它是调度器自己的状态，不占用 AgentLoop 的状态位。 */
private class ScheduleState {
    var hasPendingInput = false
    var hasPendingImmediate = false
    var hasPendingWake = false
    var debounceWaiting = false
    var batchDeadlineMs: Long? = null
    var extendNextWait = false
    var lastTypingAtMs = 0L

    var timer: Job? = null
    var wasRunning = false
    var interruptedByInput = false
    var inFocus = false
    val holds: MutableSet<HoldReason> = linkedSetOf()
}

/**
 * 决定一个聊天 agent 什么时候从 Idle 进入运行。
 *
 * 行为对齐旧 Edelweiss 的 debounce 调度：新消息到达后等一小段时间，期间继续输入就把等待往后延，
 * 但整批消息不超过 maxDelay；mention 直接启动；推理阶段来了新输入可以中断当前这次运行，
 * 已进入动作阶段（ACTING）后不再打断。
 * 不同之处在于这里没有 Driver，调度器直接调用 [Agent.start]，agent 从 IDLE 进入 REASONING，
 * 循环自己决定跑几个 step，结束后回到 IDLE。
 *
 * 每个 [Agent] 配一个调度器，构造时直接拿到实例，不经过注册表按 chat 查找。
 * 调度器不启动协程、不持有运行中的 Job，只维护防抖状态、读 [Agent.state]，
 * 调用 [Agent.start] 或 [Agent.interrupt]。agent 结束后状态回到 Idle，
 * 调度器观察这个变化再判断一次。
 *
 * 调度器由 [ChatSession] 创建并驱动，接入入站事件、typing、focus 与上下文压缩信号；
 * “已处理到哪”的持久化游标与 offline 等旧信号尚未接入。
 */
class ChatAgentScheduler(
    private val agent: Agent,
    private val debounce: DebounceConfig = DebounceConfig(),
    private val interruptInFlight: Boolean = true,
    private val now: () -> Long = System::currentTimeMillis,
    private val onRunStarted: () -> Unit = {},
    private val onRunInterrupted: () -> Unit = {},
    private val onRunSettled: (interrupted: Boolean) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val schedule = ScheduleState()

    init {
        scope.launch {
            agent.state.collect { state ->
                if (state == AgentState.IDLE) onAgentSettled()
            }
        }
    }

    /**
     * 上下文出现新输入。[immediate] 为 true（如被 @、被回复或群关联频道发帖）时跳过防抖直接启动。
     *
     * 目前调用方需要自己判断这次更新是否值得回复；接入事件游标后由调度器根据序号判断。
     */
    @Synchronized
    fun onContextUpdated(immediate: Boolean = false) {
        schedule.hasPendingInput = true
        if (immediate) schedule.hasPendingImmediate = true
        evaluate(SchedulingCause.Trigger(TriggerReason.CONTEXT_UPDATED))
    }

    @Synchronized
    fun onTyping(userId: String? = null) {
        if (userId != null && userId in debounce.typingExemptUsers) return
        schedule.lastTypingAtMs = now()
        evaluate(SchedulingCause.Trigger(TriggerReason.TYPING))
    }

    /** 当前这次运行是否处于 focus 模式；回到 IDLE 时自动失效并清零。 */
    val inFocus: Boolean
        @Synchronized get() = schedule.inFocus && agent.state.value > AgentState.IDLE

    /**
     * 让当前正在进行的运行进入 focus 模式，期间推理阶段收到新消息不会触发打断。
     *
     * 仅在 agent 处于运行态时生效，返回 false 表示当前已空闲。
     */
    @Synchronized
    fun enterFocus(): Boolean {
        if (agent.state.value == AgentState.IDLE) return false
        schedule.inFocus = true
        return true
    }

    /**
     * 让内部事件（如后台任务完成）绕过防抖启动一次运行。
     *
     * 使用独立的 [ScheduleState.hasPendingWake] 标记而非复用 [ScheduleState.hasPendingInput]：
     * agent 正在推理时不会把后台完成误当成新用户消息打断当前推理；
     * 若当前正在运行或被压缩 hold 住，待恢复空闲后会立刻启动而不会退回普通防抖。
     */
    @Synchronized
    fun wake() {
        schedule.hasPendingWake = true
        evaluate(SchedulingCause.Trigger(TriggerReason.WAKE))
    }

    /**
     * 叠加一个阻断原因，摁住调度器禁止拉起新的 agent 运行并撤掉当前防抖计时器。
     *
     * 期间到达的新消息仍保留待处理标记，待所有阻断原因全部 [release] 后再恢复调度。
     */
    @Synchronized
    fun hold(reason: HoldReason) {
        if (!schedule.holds.add(reason)) return
        evaluate(SchedulingCause.Hold(reason))
    }

    /** 解除一个阻断原因；所有阻断清空后立刻重新评估调度。 */
    @Synchronized
    fun release(reason: HoldReason) {
        if (!schedule.holds.remove(reason)) return
        evaluate(SchedulingCause.Release(reason))
    }

    /** 会话关闭时取消计时器和状态观察。agent 自己的协程作用域不在这里结束。 */
    fun close() {
        scope.cancel()
    }

    /**
     * 一次运行结束。正常结束会清掉这一批的 deadline；被输入打断的批次保留 deadline，
     * 下一次等待用 typingExtendMs，避免继续按新批次重新计时。
     */
    @Synchronized
    private fun onAgentSettled() {
        schedule.inFocus = false
        if (!schedule.wasRunning) return
        schedule.wasRunning = false
        val interrupted = schedule.interruptedByInput
        if (interrupted) {
            schedule.extendNextWait = true
        } else {
            schedule.batchDeadlineMs = null
        }
        schedule.interruptedByInput = false
        onRunSettled(interrupted)
        evaluate(SchedulingCause.Trigger(TriggerReason.AGENT_SETTLED))
    }

    @Synchronized
    private fun evaluate(cause: SchedulingCause) {
        val snapshot = SchedulingSnapshot(
            agentState = agent.state.value,
            hasPendingInput = schedule.hasPendingInput,
            hasPendingImmediate = schedule.hasPendingImmediate,
            hasPendingWake = schedule.hasPendingWake,
            debounceWaiting = schedule.debounceWaiting,
            batchDeadlineMs = schedule.batchDeadlineMs,
            extendNextWait = schedule.extendNextWait,
            lastTypingAtMs = schedule.lastTypingAtMs,
            holds = schedule.holds.toSet(),
            inFocus = schedule.inFocus,
        )
        apply(evaluateScheduling(snapshot, cause, now(), debounce, interruptInFlight))
    }

    /** 把判断结果落到计时器和 [Agent] 的语义操作上；调度器不直接改 agent 状态。 */
    private fun apply(decision: SchedulingDecision) {
        when (decision) {
            SchedulingDecision.Idle -> {
                cancelTimer(schedule)
                schedule.debounceWaiting = false
                if (!schedule.hasPendingInput) schedule.batchDeadlineMs = null
            }

            is SchedulingDecision.Wait -> {
                cancelTimer(schedule)
                schedule.batchDeadlineMs = decision.deadlineMs
                schedule.debounceWaiting = true
                schedule.extendNextWait = false
                schedule.timer = scope.launch {
                    delay(decision.delayMs.milliseconds)
                    evaluate(SchedulingCause.Trigger(TriggerReason.TIMER))
                }
            }

            SchedulingDecision.Interrupt -> {
                if (agent.interrupt()) {
                    cancelTimer(schedule)
                    schedule.debounceWaiting = false
                    schedule.interruptedByInput = true
                    schedule.extendNextWait = true
                    onRunInterrupted()
                }
            }

            SchedulingDecision.Start -> {
                cancelTimer(schedule)
                schedule.debounceWaiting = false
                schedule.extendNextWait = false
                if (agent.start()) {
                    schedule.wasRunning = true
                    schedule.inFocus = false
                    schedule.hasPendingInput = false
                    schedule.hasPendingImmediate = false
                    schedule.hasPendingWake = false
                    onRunStarted()
                }
            }
        }
    }

    private fun cancelTimer(schedule: ScheduleState) {
        schedule.timer?.cancel()
        schedule.timer = null
    }
}
