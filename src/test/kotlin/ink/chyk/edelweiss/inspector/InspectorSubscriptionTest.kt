package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmOutputContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

class InspectorSubscriptionTest {
    @Test
    fun `queued tool arguments and deltas only go to the agent subscriber at emission time`() = runBlocking {
        val args = buildJsonObject { put("command", "echo hello") }
        val call = LlmOutputContent.ToolCall("call-1", "bash", args)
        val tool = InspectorEvent("agent", "chat", "a", event = AgentEvent.ToolCallStarted(7, call))
        val delta = tool.copy(event = AgentEvent.RequestDelta(7, 0, LlmEvent.TextDelta("output")))

        InspectorConnection {}.use { client ->
            client.command("""{"type":"subscribe","chatId":"chat"}""")
            client.publish(delta)
            client.publish(tool)
            client.command("""{"type":"subscribe","agentId":"a"}""")
            client.publish(delta)
            client.publish(tool)
            client.publish(tool.copy(agentId = "b"))
            client.command("""{"type":"unsubscribe","agentId":"a"}""")
            client.publish(delta)
            client.publish(tool)

            val frames = withTimeout(2000) { client.frames.take(8).toList() }
            val events = frames.mapNotNull { it["event"]?.jsonObject }
            assertEquals(
                listOf("toolCallStarted", "requestDelta", "toolCallStarted", "toolCallStarted", "toolCallStarted"),
                events.map { it.getValue("type").jsonPrimitive.content },
            )
            assertEquals(args, events[2]["arguments"])
            for (index in listOf(0, 3, 4)) assertFalse("arguments" in events[index])
        }
    }
}
