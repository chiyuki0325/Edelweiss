package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.background.ActiveBackgroundTask
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.persistence.RequestRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

class InspectorSubscriptionTest {
    @Test
    fun `queued tool arguments and deltas only go to the agent subscriber at emission time`() = runBlocking {
        val args = buildJsonObject { put("command", "echo hello") }
        val call = ResponseItem.FunctionCall("call-1", "bash", args.toString())
        val tool = InspectorEvent("agent", "chat", "a", event = AgentEvent.ToolCallStarted(7, call))
        val delta = tool.copy(event = AgentEvent.RequestDelta(7, 0, LlmEvent.TextDelta("output")))

        val record = InspectorEvent("records", "chat", "a", request = RequestRecord(
            1, "chat", "a", "run", 7, 0, "AGENT", "model", "demo", Instant.fromEpochSeconds(0), status = "PENDING",
        ))
        InspectorConnection {}.use { client ->
            client.command("""{"type":"subscribe","chatId":"chat"}""")
            client.publish(record)
            client.publish(delta)
            client.publish(tool)
            client.command("""{"type":"subscribe","agentId":"a"}""")
            client.publish(record)
            client.publish(delta)
            client.publish(tool)
            client.publish(tool.copy(agentId = "b"))
            client.command("""{"type":"unsubscribe","agentId":"a"}""")
            client.publish(record)
            client.publish(delta)
            client.publish(tool)

            val frames = withTimeout(2000) { client.frames.take(9).toList() }
            val records = frames.mapNotNull { it["records"] }.single()
            assertEquals(json(listOf(record.request)), records.jsonObject["requests"])
            val events = frames.mapNotNull { it["event"] as? JsonObject }
            assertEquals(
                listOf("toolCallStarted", "requestDelta", "toolCallStarted", "toolCallStarted", "toolCallStarted"),
                events.map { it.getValue("type").jsonPrimitive.content },
            )
            assertEquals(args, events[2]["arguments"])
            for (index in listOf(0, 3, 4)) assertFalse("arguments" in events[index])
        }
    }

    @Test
    fun `history read failure preserves the event and following frames`() = runBlocking {
        val event = InspectorEvent("agent", "chat", "a", event = AgentEvent.RequestRetried("run", 7, 0, true))
        InspectorConnection(history = { throw java.sql.SQLException("busy") }) {}.use { client ->
            client.command("""{"type":"subscribe","agentId":"a"}""")
            client.publish(event)
            client.publish(InspectorEvent("state", "chat", "a"))
            val frames = withTimeout(2000) { client.frames.take(3).toList() }
            assertEquals("requestRetried", frames[1].getValue("event").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), frames[1].getValue("records").jsonObject["unavailable"])
            assertEquals(JsonPrimitive("state"), frames[2]["type"])
        }
    }

    @Test
    fun `background completion cannot erase a newer tool or request on the same card`() {
        val activity = AgentActivity()
        val call = ResponseItem.FunctionCall("a", "bash", buildJsonObject {
            put("command", "echo private")
            put("intention", "检查输出")
        }.toString())
        activity.update(AgentEvent.ToolCallStarted(7, call))
        activity.update(AgentEvent.ToolCallStarted(7, call.copy(callId = "b")))
        assertEquals(2, activity.preview?.count)
        val task = ActiveBackgroundTask(1, "bash", Instant.fromEpochMilliseconds(0), "")
        activity.update(AgentEvent.TaskStarted(7, "b", task))
        assertEquals(ActivityPreview("tool", "检查输出", "bash"), activity.preview)
        activity.update(AgentEvent.ToolCallEnded(7, "a", "bash", null, 20))
        assertNull(activity.preview)
        activity.update(AgentEvent.RequestDelta(8, 0, LlmEvent.ReasoningDelta("下一步")))
        activity.update(AgentEvent.ToolCallEnded(7, "b", "bash", null, 80))
        assertEquals("下一步", activity.preview?.text)
        activity.update(AgentEvent.RequestRetried("run", 8, 0, true))
        assertNull(activity.preview)
    }
}
