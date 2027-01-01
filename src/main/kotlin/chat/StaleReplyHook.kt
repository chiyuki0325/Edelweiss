package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.LlmCallDecision
import ink.chyk.edelweiss.chat.tools.sendmessage.SEND_MESSAGE_TOOL_NAME
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.parseArguments
import ink.chyk.edelweiss.llm.responses.functionCall
import kotlinx.serialization.json.JsonObject

internal class StaleReplyHook(
    private val agent: Agent,
    private val chat: ChatWakeSource,
    private val enabled: () -> Boolean = { true },
) : AgentHook {
    override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int): LlmCallDecision {
        if (enabled() && agent.tempStates[ASSIGNED_WORK] != true && chat.shouldDiscard()) {
            val calls = result.output.mapNotNull { it.functionCall() }
            val assigned = calls.any { invocation ->
                agent.tools.any { it is ChatWorkTool && it.name == invocation.name } &&
                    (LlmJson.parseArguments(invocation.arguments) as? JsonObject)?.taskBasis == TaskBasis.ASSIGNED
            }
            if (!assigned && calls.any { it.name == SEND_MESSAGE_TOOL_NAME }) return LlmCallDecision.Discard
        }
        chat.accepted()
        return LlmCallDecision.Accept(result)
    }
}
