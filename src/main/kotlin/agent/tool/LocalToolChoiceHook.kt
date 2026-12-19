package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.LlmCallDecision
import ink.chyk.edelweiss.agent.LlmEventDecision
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import org.slf4j.LoggerFactory

/**
 * 在本进程里实现 `LOCAL_FORCE` / `LOCAL_NONE`，由 [AgentRegistry] 按 [AgentSpec.localToolChoice] 挂载。
 *
 * 这两个取值不会被写进协议请求：`LOCAL_FORCE` 不要求后端一定返回工具调用，
 * `LOCAL_NONE` 也不强制后端的 `tool_choice`，所以仍保留完整的 `tools` 列表，前方请求字节与正常对话一致，
 * 命中提供商的 KV 前缀缓存。模型没按要求做的时候，本地重发一次请求。
 *
 * 重试是「追加到末尾」而不是改写历史：违规的 assistant 输出和纠偏提示临时接在 [LlmCall.messages] 后面，
 * 这些消息不写进 journal，只在本次 step 的重试里存在。
 *
 * 重试上限复用 [ink.chyk.edelweiss.config.ModelConfig.localForceMaxRetries]，与旧版 TS 实现保持一致：
 * 用尽后不再纠缠，打一条 warn 就放行，把决定权交回给模型自己。
 */
class LocalToolChoiceHook(
    private val agentId: String,
    private val toolChoice: ToolChoice,
    private val maxRetries: Int,
) : AgentHook {
    init {
        require(toolChoice == ToolChoice.LOCAL_FORCE || toolChoice == ToolChoice.LOCAL_NONE) {
            "LocalToolChoiceHook only handles LOCAL_FORCE or LOCAL_NONE, got $toolChoice"
        }
        require(maxRetries >= 0) { "maxRetries must not be negative" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * `LOCAL_NONE` 在流式阶段就掐断第一次工具调用：此时模型还在吐参数，没有进入 ACTING，
     * 状态仍停在 REASONING，可以被打断，也省下后半段生成。
     */
    override suspend fun onLlmEvent(call: LlmCall, event: LlmEvent, attempt: Int): LlmEventDecision {
        if (toolChoice != ToolChoice.LOCAL_NONE) return LlmEventDecision.Continue
        if (event !is LlmEvent.ToolCallDelta) return LlmEventDecision.Continue
        if (call.tools.isEmpty() || attempt >= maxRetries) return LlmEventDecision.Continue
        return LlmEventDecision.AbortAndRetry(call.withCorrection())
    }

    override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision {
        if (call.tools.isEmpty()) return LlmCallDecision.Accept(result)
        return when (toolChoice) {
            ToolChoice.LOCAL_FORCE -> afterLocalForce(call, result, attempt)
            ToolChoice.LOCAL_NONE -> afterLocalNone(call, result, attempt)
            else -> LlmCallDecision.Accept(result)
        }
    }

    private fun afterLocalForce(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision {
        if (result.content.any { it is LlmOutputContent.ToolCall }) return LlmCallDecision.Accept(result)
        if (attempt < maxRetries) return LlmCallDecision.Retry(call.withCorrection(violation = result))

        logger.warn(
            "LOCAL_FORCE gave up after {} attempts, accepting a reply without tool calls: agentId={}",
            attempt + 1,
            agentId,
        )
        return LlmCallDecision.Accept(result)
    }

    /** `LOCAL_NONE` 的兜底：没先发 delta 就直接返回 ToolCall，或者重试额度已用尽但仍带工具调用。 */
    private fun afterLocalNone(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision {
        val toolCall = result.content.filterIsInstance<LlmOutputContent.ToolCall>().firstOrNull()
            ?: return LlmCallDecision.Accept(result)
        if (attempt < maxRetries) return LlmCallDecision.Retry(call.withCorrection(violation = result))

        logger.warn(
            "LOCAL_NONE gave up after {} attempts, stripping tool calls from the reply: agentId={} tool={}",
            attempt + 1,
            agentId,
            toolCall.name,
        )
        return LlmCallDecision.Accept(result.copy(content = result.content.filterNot { it is LlmOutputContent.ToolCall }))
    }

    /**
     * 在请求末尾接上纠偏提示。
     *
     * [violation] 是上一轮被拒的模型输出，接在纠偏提示前面，让模型看得见自己刚说了什么、又为什么被打回。
     */
    private fun LlmCall.withCorrection(violation: LlmResult? = null): LlmCall {
        val correction = when (toolChoice) {
            ToolChoice.LOCAL_FORCE ->
                "You must call at least one tool in this turn. " +
                    "Pick the tool that best matches what you are trying to do and call it now."

            else -> "DO NOT CALL ANY TOOLS."
        }
        return copy(
            messages = messages +
                listOfNotNull(violation?.let { LlmMessage.Assistant(it.content) }) +
                LlmMessage.User(listOf(LlmInputContent.Text(correction))),
        )
    }
}
