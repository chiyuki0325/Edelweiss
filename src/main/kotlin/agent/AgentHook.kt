package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.LlmResult
import kotlinx.serialization.json.JsonObject

data class ValidatedToolCall(
    val call: ResponseItem.FunctionCall,
    val metadata: JsonObject,
)

/** 一次运行结束的原因，由 [AgentLoop] 在回到 IDLE 时判定。 */
enum class RunEndReason {
    /** 模型不再要求继续，运行自然收尾。 */
    COMPLETED,

    /** 被 [AgentLoop.interrupt] 或外部取消打断。 */
    INTERRUPTED,

    /** 跑满 `maxSteps` 时还有 `stillWorking` 的工具调用等待后续跟进。 */
    MAX_STEPS,

    /** 本轮提前停止。 */
    STOPPED,

    /** 循环里抛出了未捕获异常。 */
    FAILED,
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

    /** 丢弃整个模型输出，由正常的步末调度决定是否继续。 */
    data object Discard : LlmCallDecision

    /** 丢弃本次输出，带上 [nextCall] 在当前 step 内重新请求。 */
    data class Retry(val nextCall: LlmCall) : LlmCallDecision
}

enum class ObserveDecision { CONTINUE, STOP }

interface AgentHook {
    fun onRunStart(reasons: List<RunTrigger>) {}

    fun onStepStart(reasons: List<RunTrigger>) {}

    /** 本次观察接收完输入后按注册顺序调用。重试同一次模型请求时不会重新观察。 */
    suspend fun afterObserve(session: Session): ObserveDecision = ObserveDecision.CONTINUE

    /** 在每次发起模型请求前调用（包括同一步内的重试），可以返回调整后的请求。 */
    suspend fun beforeLlmCall(call: LlmCall, attempt: Int): LlmCall = call

    /**
     * 在流式接收模型事件时调用，早于 [AgentLoop] 把状态切到 [AgentState.ACTING]。
     */
    suspend fun onLlmEvent(call: LlmCall, event: LlmEvent, attempt: Int): LlmEventDecision =
        LlmEventDecision.Continue

    suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision =
        LlmCallDecision.Accept(result)

    /** 按模型写出顺序提供本步通过校验的调用，此时所有泳道都还没有启动。 */
    suspend fun beforeTools(calls: List<ValidatedToolCall>) {}

    /**
     * 一轮运行收尾时、状态切回 [AgentState.IDLE] 之前调用。
     *
     * 正常收尾、跑满 `maxSteps`、循环出错都会调；被打断或取消时不调。
     */
    suspend fun onRunEnd(result: RunResult) {}
}
