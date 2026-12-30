package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.subagent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.InMemoryAgentMailboxStore
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray

class AgentRequestTest {
    @Test
    fun `retry shows the rewritten request alongside the original step history`() = runBlocking {
        val sequencer = InMemorySequencer()
        val inbox = AgentInboxTimeline("test", null, InMemoryAgentMailboxStore(sequencer))
        val hook = object : AgentHook {
            override suspend fun beforeLlmCall(call: LlmCall, attempt: Int) =
                call.copy(system = "attempt $attempt")

            override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int) =
                if (attempt == 0) LlmCallDecision.Retry(call.copy(input = JsonArray(emptyList())))
                else LlmCallDecision.Accept(result)
        }
        val calls = mutableListOf<LlmCall>()
        val llm = scriptedLlm { _, call ->
            calls += call
            listOf(LlmOutputContent.Text("ok"))
        }
        newTestAgent("test", llm, listOf(inbox), hooks = listOf(hook), sequencer = sequencer).use { agent ->
            val requests = mutableListOf<AgentRequest>()
            agent.addEventListener { if (it is AgentEvent.RequestStarted) requests += it.request }
            val original = agent.receive("child", AgentMessageType.MESSAGE, "before")
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            agent.receive("child", AgentMessageType.MESSAGE, "after")

            val request = assertNotNull(agent.lastRequest)
            assertEquals(calls, requests.map { it.call })
            assertEquals(listOf(0, 1), requests.map { it.attempt })
            assertEquals(listOf(original), request.snapshot.entries)
            assertEquals(1, request.attempt)
            assertEquals("attempt 1", request.call.system)
            assertEquals(calls.last(), request.call)
        }
    }
}
