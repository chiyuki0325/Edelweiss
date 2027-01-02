package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.InMemorySession
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.chat.tools.sendmessage.HumanLikenessTracker
import ink.chyk.edelweiss.chat.tools.sendmessage.SendMessageContext
import ink.chyk.edelweiss.config.HumanLikenessConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.ResponseItem.FunctionCall
import ink.chyk.edelweiss.llm.responses.ResponseItem.FunctionCallOutput
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.io.TempDir

class SessionLoopTest {
    @TempDir lateinit var dir: Path
    private val file get() = dir.resolve("session.db").toString()
    private val done = ResponseItem.Message("assistant", listOf(ContentItem.OutputText("done")))

    private fun tool(
        name: String,
        policy: ToolRecoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
        run: suspend () -> String,
    ) = object : AgentTool {
        override val name = name
        override val parameters = buildJsonObject {}
        override val lane = ToolExecutionLane.PARALLEL
        override val recoveryPolicy = policy
        override suspend fun execute(arguments: JsonElement, metadata: JsonObject) = ToolOutcome.text(run())
    }

    private suspend fun Session.items() = history().map { (it.entry as ModelItem).decode() }

    @Test
    fun `a fast result is durable before the slow tool finishes and messages wait for both`() = runBlocking {
        val output = listOf(FunctionCall("a", "slow", "{}"), FunctionCall("b", "fast", "{}"))
        val slow = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val other = SqliteSession("test", openDatabase(file))
        val requests = mutableListOf<String>()
        val llm = scriptedLlm { n, call ->
            requests += call.input.toString()
            if (n == 1) output.map { it.toJson() } else listOf(done.toJson())
        }
        AgentRegistry(openDatabase(file), mapOf("fake" to llm)).use { registry ->
            var observations = 0
            val agent = registry.getOrCreate("test") {
                AgentSpec("fake", "room",
                    observe = { listOf(Observation(Instant.DISTANT_PAST, ModelItem.of(inputMessage("user", "note-${++observations}")))) },
                    hooks = { listOf(object : AgentHook {
                        override suspend fun afterObserve(session: Session): ObserveDecision {
                            if (observations == 2) session.append(ModelItem.of(inputMessage("developer", "feedback")))
                            return ObserveDecision.CONTINUE
                        }
                    }) },
                    tools = {
                        listOf(
                            tool("slow") {
                                started.complete(Unit)
                                slow.await()
                                "slow result"
                            },
                            tool("fast") {
                                started.await()
                                "fast result"
                            },
                        )
                    },
                )
            }
            val running = async { agent.runAndAwait() }
            try {
                withTimeout(5000) {
                    while (other.history().size < 4) delay(10)
                }
                assertEquals(listOf(inputMessage("user", "note-1")) + output +
                    FunctionCallOutput("b", "fast result"), other.items())
            } finally {
                slow.complete(Unit)
            }
            assertEquals(RunEndReason.COMPLETED, running.await().reason)
            val items = other.items()
            assertEquals(listOf(FunctionCallOutput("a", "slow result"), inputMessage("user", "note-2"),
                inputMessage("developer", "feedback"), done), items.takeLast(4))
            assertEquals(JsonArray(items.dropLast(1).map { it.toJson() }), LlmJson.parseToJsonElement(requests.last()))
        }
    }

    @Test
    fun `recovery closes only unfinished calls before observation without repeating side effects`() = runBlocking {
        val stored = SqliteSession("test", openDatabase(file))
        stored.appendOutput("fake", listOf(
            FunctionCall("1", "read", "{}"), FunctionCall("2", "read", "{}"),
            FunctionCall("3", "send", "{}"), FunctionCall("4", "removed", "{}"),
        ).map { it.toJson() })
        stored.append(ModelItem.of(FunctionCallOutput("2", "already done")))
        val executed = mutableListOf<String>()
        val llm = scriptedLlm { _, _ -> listOf(done.toJson()) }
        AgentRegistry(openDatabase(file), mapOf("fake" to llm)).use { registry ->
            val agent = registry.getOrCreate("test") {
                AgentSpec("fake", "room",
                    tools = { listOf(
                        tool("read", ToolRecoveryPolicy.RETRYABLE) { executed += "read"; "recovered" },
                        tool("send") { executed += "send"; "sent" },
                    ) },
                    observe = {
                        check(stored.context("fake").unfinishedCalls().isEmpty())
                        listOf(Observation(Instant.DISTANT_PAST, ModelItem.of(inputMessage("user", "new"))))
                    },
                )
            }
            repeat(2) { assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason) }
        }
        val results = stored.items().filterIsInstance<FunctionCallOutput>()
        assertEquals(listOf("read"), executed)
        assertEquals(4, results.size)
        val byId = results.associateBy { it.callId }
        assertEquals(FunctionCallOutput("1", "recovered"), byId["1"])
        assertContains(byId.getValue("3").output.toString(), "unknown whether")
        assertContains(byId.getValue("4").output.toString(), "Unknown tool")
    }

    @Test
    fun `a rejected draft leaves neither history nor side effects`() = runBlocking {
        val llm = scriptedLlm { n, _ ->
            if (n == 1) listOf(FunctionCall("bad", "send", "{}").toJson()) else listOf(done.toJson())
        }
        var sent = false
        val retry = object : AgentHook {
            override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int) =
                if (attempt == 0) LlmCallDecision.Retry(call) else LlmCallDecision.Accept(result)
        }
        newTestAgent("test", llm, tools = listOf(tool("send") { sent = true; "sent" }), hooks = listOf(retry)).use {
            assertEquals(RunEndReason.COMPLETED, it.runAndAwait().reason)
            assertFalse(sent)
            assertEquals(listOf(done), it.session.items())
        }
    }

    @Test
    fun `cancelled tool leaves a recoverable call and no interleaved message`() = runBlocking {
        val call = FunctionCall("interrupted", "send", "{}")
        var requests = 0
        val llm = scriptedLlm { n, _ ->
            requests++
            if (n == 1) listOf(call.toJson()) else listOf(done.toJson())
        }
        val send = tool("send") { throw CancellationException("tool interrupted") }
        newTestAgent("test", llm, tools = listOf(send)).use {
            assertEquals(RunEndReason.INTERRUPTED, it.runAndAwait().reason)
            assertEquals(listOf(call), it.session.items())
            assertEquals(1, requests)
            assertEquals(RunEndReason.COMPLETED, it.runAndAwait().reason)
            val result = it.session.items()[1] as FunctionCallOutput
            assertEquals("interrupted", result.callId)
            assertContains(result.output.toString(), "unknown whether")
        }
    }

    @Test
    fun `only current hits trigger feedback but counts include earlier sends`() = runBlocking {
        val tracker = HumanLikenessTracker(HumanLikenessConfig(reducePersonaWords = mapOf("喵" to 2)))
        val session = InMemorySession("chat")
        suspend fun send(text: String) {
            tracker.afterSend(SendMessageContext(text, null, false, false, false, TemporaryStates()), "42")
            tracker.afterObserve(session)
        }
        send("晚安喵。")
        send("收到")
        send("喵")
        send("好的。")
        val feedback = session.items().map {
            ((it as ResponseItem.Message).content.single() as ContentItem.InputText).text
        }
        assertEquals(3, feedback.size)
        assertContains(feedback[1], "喵")
        assertFalse("trailing-period" in feedback[1])
        assertContains(feedback[2], "name=\"trailing-period\" count=\"2\"")
        assertFalse("喵" in feedback[2])
    }

    @Test
    fun `a final send leaves feedback for the next observation only`() = runBlocking {
        val tracker = HumanLikenessTracker(HumanLikenessConfig())
        val send = object : AgentTool {
            override val name = "send"
            override val parameters = buildJsonObject {}
            override suspend fun execute(arguments: JsonElement, metadata: JsonObject): ToolOutcome {
                tracker.afterSend(SendMessageContext("晚安。", null, false, false, false, TemporaryStates()), "42")
                return ToolOutcome.text("sent", stillWorking = false)
            }
        }
        val requests = mutableListOf<String>()
        val llm = scriptedLlm { n, call ->
            requests += call.input.toString()
            if (n == 1) listOf(FunctionCall("a", "send", "{}").toJson()) else listOf(done.toJson())
        }
        AgentRegistry(openDatabase(file), mapOf("fake" to llm)).use { registry ->
            var observations = 0
            val agent = registry.getOrCreate("test") {
                AgentSpec("fake", "room", tools = { listOf(send) }, hooks = { listOf(tracker) },
                    observe = { listOf(Observation(Instant.DISTANT_PAST, ModelItem.of(inputMessage("user", "note-${++observations}")))) })
            }
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertEquals(FunctionCallOutput("a", "sent"), agent.session.items().last())
            repeat(2) { assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason) }
            val messages = agent.session.items().filterIsInstance<ResponseItem.Message>()
            assertEquals(listOf("user", "user", "developer", "assistant", "user", "assistant"), messages.map { it.role })
            val feedback = messages[2]
            assertContains((feedback.content.single() as ContentItem.InputText).text, "trailing-period")
            assertEquals(feedback.toJson(), (LlmJson.parseToJsonElement(requests[1]) as JsonArray).last())
        }
    }
}
