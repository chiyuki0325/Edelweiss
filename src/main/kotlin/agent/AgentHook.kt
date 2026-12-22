package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 一次运行结束的原因，由 [AgentLoop] 在回到 IDLE 时判定。 */
enum class RunEndReason {
    /** 模型不再要求继续，运行自然收尾。 */
    COMPLETED,

    /** 被 [AgentLoop.interrupt] 或外部取消打断。 */
    INTERRUPTED,

    /** 跑满 `maxSteps` 时还有 `stillWorking` 的工具调用等待后续跟进。 */
    MAX_STEPS,

    /** 有 [AgentHook] 在 step 前或 step 完成后要求停下，如上下文用满或前置压缩失败。 */
    STOPPED,

    /** 循环里抛出了未捕获异常。 */
    FAILED,
}

/**
 * [Agent] 对外发出的只读运行事件，供 [Agent.addEventListener] 动态监听。
 *
 * 所有事件都是不可变的事后事实，不干涉执行流；未来需要观测更多节点时直接在这里追加子类型即可。
 */
@Serializable
sealed interface AgentEvent {
    @Serializable
    @SerialName("requestStarted")
    data class RequestStarted(val seq: Long, val attempt: Int) : AgentEvent

    /** 一次运行结束、状态已切回 [AgentState.IDLE] 且内部生命周期锁已释放。 */
    @Serializable
    @SerialName("runEnded")
    data class RunEnded(val reason: RunEndReason) : AgentEvent

    /**
     * 一个 step 已落盘并走完 [AgentHook.onStepComplete]。
     *
     * [stepNumber] 从 1 开始计；[willContinue] 表示循环接下来真的还会再跑一个 step，
     * 已到 `maxSteps` 或 step 的 hook 要求停下时为 false；
     * [readUpToSeq] 是这一步快照读到的最新外部序号，调度器据此裁掉已被本步看到的运行原因。
     */
    @Serializable
    @SerialName("stepCompleted")
    data class StepCompleted(
        val stepNumber: Int,
        val willContinue: Boolean,
        val readUpToSeq: Long,
    ) : AgentEvent

    /** 一个通过校验的工具调用开始真正执行。 */
    @Serializable
    @SerialName("toolCallStarted")
    data class ToolCallStarted(val callId: String, val toolName: String) : AgentEvent

    /** 一个工具调用执行结束；[stillWorking] 是该工具结果要求循环继续的标记。 */
    @Serializable
    @SerialName("toolCallEnded")
    data class ToolCallEnded(
        val callId: String,
        val toolName: String,
        val stillWorking: Boolean,
    ) : AgentEvent
}

/** [AgentHook.beforeStep] 对即将发起的这一步的处置结果。 */
sealed interface PreStepDecision {
    /** 直接用当前快照发起模型请求。 */
    data object Proceed : PreStepDecision

    /** 上下文已更新（例如前置压缩推进了切点），需重新取一次快照后再发请求。 */
    data object RefreshSnapshot : PreStepDecision

    /** 本次运行到此为止，不发起这一步的模型请求。 */
    data object Stop : PreStepDecision
}

/** [AgentHook.onLlmEvent] 对流式事件的处置结果。 */
sealed interface LlmEventDecision {
    data object Continue : LlmEventDecision

    /** 立刻中断当前这次模型请求，带上 [nextCall] 重新发起。 */
    data class AbortAndRetry(val nextCall: LlmCall) : LlmEventDecision
}

/** [AgentHook.afterLlmCall] 对模型完整返回的处置结果。 */
sealed interface LlmCallDecision {
    data class Accept(val result: LlmResult) : LlmCallDecision

    /** 丢弃本次输出，带上 [nextCall] 在当前 step 内重新请求。 */
    data class Retry(val nextCall: LlmCall) : LlmCallDecision
}

/** [AgentHook.onStepComplete] 对「接下来还跑不跑」的处置结果。 */
sealed interface StepDecision {
    data object Continue : StepDecision

    /** 本次运行到此为止，不再发起下一个 step。 */
    data object Stop : StepDecision
}

/**
 * 一个已完成 step 的输入与用量。
 *
 * [snapshot] 是这个 step 开始时交给模型的上下文，[step] 是落盘后的记录；两者合起来能估出下一次请求的输入体积，
 * 压缩和用满判定就靠这个数。
 */
data class StepCompletion(
    val snapshot: AgentContext.Snapshot,
    val step: AgentStep,
    val usage: LlmUsage,
)

/**
 * 挂在 agent 运行生命周期上的扩展点，通过 [AgentSpec.hooks] 装配给 [AgentLoop]。
 *
 * 切点只覆盖当下需要的几段：运行开始与结束、每次模型请求前后、每个 step 完成。
 * 历史消息的改写和单个工具的调用拦截不在这里：前者会破坏时间线归并与 KV 前缀缓存，
 * 后者依赖 `send_message` 自己的业务上下文，继续留在工具内部。
 *
 * 回调都在运行协程里同步执行，[AgentLoop] 内部的状态切换已经先完成；
 * 回调抛出的异常由 [AgentLoop] 记录日志后忽略，不会中断运行，取消信号例外。
 */
interface AgentHook {
    /** 运行启动之后、第一个 step 之前调用。 */
    fun onRunStart() {}

    /**
     * 每次取完上下文快照、发起模型请求之前调用，此时 [AgentLoop] 处于可打断的 [AgentState.REASONING]。
     *
     * 返回 [PreStepDecision.RefreshSnapshot] 时循环会重新取一次快照再发请求；
     * 返回 [PreStepDecision.Stop] 时本次运行就此收尾，不发起模型请求。
     */
    suspend fun beforeStep(snapshot: AgentContext.Snapshot): PreStepDecision = PreStepDecision.Proceed

    /** 在每次发起模型请求前调用（包括同一步内的重试），可以返回调整后的请求。 */
    suspend fun beforeLlmCall(call: LlmCall, attempt: Int): LlmCall = call

    /**
     * 在流式接收模型事件时调用，早于 [AgentLoop] 把状态切到 [AgentState.ACTING]。
     */
    suspend fun onLlmEvent(call: LlmCall, event: LlmEvent, attempt: Int): LlmEventDecision =
        LlmEventDecision.Continue

    /**
     * 在模型完整返回后、写进 journal 和执行工具之前调用。
     *
     * 返回 [LlmCallDecision.Retry] 时本次输出不会落到 journal，只在当前 step 内用新请求重试。
     */
    suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision =
        LlmCallDecision.Accept(result)

    /**
     * 每个 step 落盘之后调用，此时 [AgentLoop] 处于不可打断的 [AgentState.AFTER_STEP]。
     * 返回 [StepDecision.Stop] 时本次运行就此收尾。
     */
    suspend fun onStepComplete(completion: StepCompletion): StepDecision = StepDecision.Continue

    /**
     * 一轮运行收尾时、状态切回 [AgentState.IDLE] 之前调用。
     *
     * 正常收尾、跑满 `maxSteps`、循环出错都会调；被打断或取消时不调。
     */
    suspend fun onRunEnd(result: RunResult) {}
}
