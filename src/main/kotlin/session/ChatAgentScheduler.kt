package ink.chyk.edelweiss.session

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * agent 调度参数，行为对齐旧 Edelweiss 的 debounce 配置。
 *
 * 第一批消息到达时用 initialDelayMs 作为首次等待；等待期间再来消息或 typing，改用
 * typingExtendMs 往后延；整批消息最晚在 maxDelayMs 后启动。
 *
 * TODO：暂未详细设计。目前仅为了过编译，后续跟AgentTool一起做详细设计。
 */
data class SchedulingConfig(
    val initialDelayMs: Long = 5_000,
    val typingExtendMs: Long = 5_000,
    val maxDelayMs: Long = 30_000,
    val interruptInFlight: Boolean = true,
) {
    init {
        require(initialDelayMs >= 0) { "initialDelayMs不能为负数" }
        require(typingExtendMs >= 0) { "typingExtendMs不能为负数" }
        require(maxDelayMs >= 0) { "maxDelayMs不能为负数" }
    }
}

/** 调度重新判断的触发来源；不同来源对等待和启动的处理不完全一样。 */
enum class SchedulingCause {
    /** 上下文因为新消息更新。 */
    CONTEXT_UPDATED,
    TYPING,
    /** 防抖计时器到期，只负责把调度器叫醒。 */
    TIMER,
    /** agent 一次运行结束，状态回到 Idle。 */
    AGENT_SETTLED,
    /** 工具、子 agent 等内部事件显式要求启动。 */
    WAKE,
    /** 上下文压缩周期结束，恢复调度判断。 */
    COMPACTION_SETTLED,
}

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
 * 一次调度判断看到的全部事实。
 *
 * hasPendingInput 目前由调用方在上下文更新时置位，启动一次运行后清掉；接入事件游标后应改为
 * 比较“已处理到的位置”和上下文最新位置，避免把编辑、反应等不触发回复的事件也算进来。
 */
data class SchedulingSnapshot(
    val agentState: AgentState,
    val hasPendingInput: Boolean,
    val hasPendingMention: Boolean,
    val debounceWaiting: Boolean,
    val batchDeadlineMs: Long?,
    val extendNextWait: Boolean,
    val lastTypingAtMs: Long,
    val compacting: Boolean = false,
)

/** typing 在这段时间内仍算“正在输入”，可以继续延长等待。 */
private const val TYPING_VALIDITY_MS = 6_000L

/**
 * 只做判断，不碰 agent 和计时器。到达这里时外部状态已经收拢成一个快照。
 *
 * 判断顺序沿用旧调度器：
 * - 正在运行（[AgentState.REASONING] / [AgentState.ACTING]）：只在 REASONING 且有新输入、
 *   允许中断、未到批次上限时中断；ACTING 不允许打断，其余情况等本次运行自己结束。
 * - 没有待处理输入：空闲。
 * - mention：绕过防抖直接启动。
 * - 到达批次 deadline：启动。
 * - Timer 到期且最近没有 typing：启动。
 * - 其余情况继续等待，普通等待用 initialDelayMs，已经在等或由 typing 触发时用 typingExtendMs，
 *   并且都不能超过批次 deadline。
 */
fun evaluateScheduling(
    snapshot: SchedulingSnapshot,
    cause: SchedulingCause,
    nowMs: Long,
    config: SchedulingConfig,
): SchedulingDecision {
    val deadlineMs = snapshot.batchDeadlineMs ?: (nowMs + config.maxDelayMs)
    val deadlineExpired = nowMs >= deadlineMs

    if (snapshot.compacting) return SchedulingDecision.Idle

    if (snapshot.agentState > AgentState.IDLE) {
        if (
            config.interruptInFlight &&
            snapshot.agentState == AgentState.REASONING &&
            snapshot.hasPendingInput &&
            !deadlineExpired
        ) {
            return SchedulingDecision.Interrupt
        }
        return SchedulingDecision.Idle
    }

    if (cause == SchedulingCause.WAKE) return SchedulingDecision.Start
    if (!snapshot.hasPendingInput) return SchedulingDecision.Idle
    if (snapshot.hasPendingMention) return SchedulingDecision.Start
    if (deadlineExpired) return SchedulingDecision.Start

    val typingIsRecent = nowMs - snapshot.lastTypingAtMs < TYPING_VALIDITY_MS
    if (cause == SchedulingCause.TIMER && !typingIsRecent) return SchedulingDecision.Start

    val preferredDelayMs =
        if (snapshot.debounceWaiting || snapshot.extendNextWait || cause == SchedulingCause.TYPING) {
            config.typingExtendMs
        } else {
            config.initialDelayMs
        }

    return SchedulingDecision.Wait(
        delayMs = minOf(preferredDelayMs, maxOf(0, deadlineMs - nowMs)),
        deadlineMs = deadlineMs,
    )
}

/** 一个 agent 对应的调度状态；它是调度器自己的状态，不占用 AgentLoop 的状态位。 */
private class ScheduleState {
    var hasPendingInput = false
    var hasPendingMention = false
    var debounceWaiting = false
    var batchDeadlineMs: Long? = null
    var extendNextWait = false
    var lastTypingAtMs = 0L

    var timer: Job? = null
    var wasRunning = false
    var interruptedByInput = false
    var compacting = false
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
 * 每个 [Agent] 配一个调度器，构造时直接拿到句柄，不经过注册表按 chat 查找。
 * 调度器不启动协程、不持有运行中的 Job，只维护防抖状态、读 [Agent.state]，
 * 调用 [Agent.start] 或 [Agent.interrupt]。agent 结束后状态回到 Idle，
 * 调度器观察这个变化再判断一次。
 *
 * 调度器由 [ChatSession] 创建并驱动，接入入站事件、typing 与上下文压缩信号；
 * “已处理到哪”的持久化游标、offline 与 focus 等旧信号尚未接入。
 */
class ChatAgentScheduler(
    private val agent: Agent,
    private val config: SchedulingConfig = SchedulingConfig(),
    private val now: () -> Long = System::currentTimeMillis,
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
     * 上下文出现新输入。mentionsMe 为 true 时这一批不再防抖，直接启动。
     *
     * 目前调用方需要自己判断这次更新是否值得回复；接入事件游标后由调度器根据序号判断。
     */
    @Synchronized
    fun onContextUpdated(mentionsMe: Boolean = false) {
        schedule.hasPendingInput = true
        if (mentionsMe) schedule.hasPendingMention = true
        evaluate(SchedulingCause.CONTEXT_UPDATED)
    }

    @Synchronized
    fun onTyping() {
        schedule.lastTypingAtMs = now()
        evaluate(SchedulingCause.TYPING)
    }

    /** 让内部事件绕过防抖启动一次运行。 */
    @Synchronized
    fun wake() {
        schedule.hasPendingInput = true
        evaluate(SchedulingCause.WAKE)
    }

    /**
     * 标记当前是否处于上下文压缩周期。
     *
     * 为 true 时阻断调度器拉起新的 agent 运行，让出 LLM 提供商配额并避免上下文继续增长；
     * 期间到达的新消息仍保留待处理标记，置回 false 后立刻重新评估调度。
     */
    @Synchronized
    fun setCompacting(compacting: Boolean) {
        if (schedule.compacting == compacting) return
        schedule.compacting = compacting
        if (compacting) {
            cancelTimer(schedule)
            schedule.debounceWaiting = false
        } else {
            evaluate(SchedulingCause.COMPACTION_SETTLED)
        }
    }

    /** Spring 关闭时取消计时器和状态观察。agent 自己的协程作用域不在这里结束。 */
    fun close() {
        scope.cancel()
    }

    /**
     * 一次运行结束。正常结束会清掉这一批的 deadline；被输入打断的批次保留 deadline，
     * 下一次等待用 typingExtendMs，避免继续按新批次重新计时。
     */
    @Synchronized
    private fun onAgentSettled() {
        if (!schedule.wasRunning) return
        schedule.wasRunning = false
        if (schedule.interruptedByInput) {
            schedule.extendNextWait = true
        } else {
            schedule.batchDeadlineMs = null
        }
        schedule.interruptedByInput = false
        evaluate(SchedulingCause.AGENT_SETTLED)
    }

    @Synchronized
    private fun evaluate(cause: SchedulingCause) {
        val snapshot = SchedulingSnapshot(
            agentState = agent.state.value,
            hasPendingInput = schedule.hasPendingInput,
            hasPendingMention = schedule.hasPendingMention,
            debounceWaiting = schedule.debounceWaiting,
            batchDeadlineMs = schedule.batchDeadlineMs,
            extendNextWait = schedule.extendNextWait,
            lastTypingAtMs = schedule.lastTypingAtMs,
            compacting = schedule.compacting,
        )
        apply(evaluateScheduling(snapshot, cause, now(), config))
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
                    delay(decision.delayMs)
                    evaluate(SchedulingCause.TIMER)
                }
            }

            SchedulingDecision.Interrupt -> {
                if (agent.interrupt()) {
                    cancelTimer(schedule)
                    schedule.debounceWaiting = false
                    schedule.interruptedByInput = true
                    schedule.extendNextWait = true
                }
            }

            SchedulingDecision.Start -> {
                cancelTimer(schedule)
                schedule.debounceWaiting = false
                schedule.extendNextWait = false
                if (agent.start()) {
                    schedule.wasRunning = true
                    schedule.hasPendingInput = false
                    schedule.hasPendingMention = false
                }
            }
        }
    }

    private fun cancelTimer(schedule: ScheduleState) {
        schedule.timer?.cancel()
        schedule.timer = null
    }
}
