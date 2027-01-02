package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.LlmCallDecision
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmResult

internal class StaleOutputHook(
    private val agent: Agent,
    private val chat: ChatWakeSource,
    private val chatActive: () -> Boolean = { true },
) : AgentHook {
    override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision {
        val discardable = agent.tempStates[ASSIGNED_WORK] != true && chatActive()
        if (!chat.tryAcceptOutput(discardable)) return LlmCallDecision.Discard
        return LlmCallDecision.Accept(result)
    }
}
