package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir

class AgentRunTest {
    @TempDir lateinit var dir: Path
    private val runs by lazy { AgentRunRepository(openDatabase(dir.resolve("test.db").toString())) }

    @Test
    fun `recovered hook and tool errors remain visible on a successful run`(): Unit = runBlocking {
        val args = buildJsonObject {}
        val llm = scriptedLlm { step, _ ->
            if (step == 1) listOf(
                LlmOutputContent.ToolCall("a", "unknown", args),
                LlmOutputContent.ToolCall("b", "broken", args),
            ) else listOf(LlmOutputContent.Text("ok"))
        }
        val hook = object : AgentHook {
            override fun onRunStart(reasons: List<RunTrigger>) = error("start hook failed")
            override suspend fun beforeStep(snapshot: AgentContext.Snapshot) = error("step hook failed")
        }
        val tool = object : AgentTool {
            override val name = "broken"
            override val description = "tool"
            override val parameters = args
            override suspend fun execute(arguments: JsonElement, metadata: JsonObject) = error("tool failed")
        }
        newTestAgent("a", llm, tools = listOf(tool), hooks = listOf(hook), runRepository = runs).use { agent ->
            val done = CompletableDeferred<Unit>()
            agent.addEventListener { if (it is AgentEvent.RunEnded) done.complete(Unit) }
            assertTrue(agent.start(listOf(BackgroundTaskCompleted(42))))
            withTimeout(5000) { done.await() }
        }
        val run = runs.latest("a").single()
        assertEquals("COMPLETED", run.endReason)
        assertEquals("42", run.triggers.single().getValue("taskId").jsonPrimitive.content)
        assertNull(run.error)
        val issues = runs.errors("a", listOf(run.runId))
        assertEquals(setOf("hook", "validation", "tool"), issues.map { it.source }.toSet())
        assertEquals("b", issues.single { it.source == "tool" }.callId)
        assertTrue(issues.any { it.error.stackTrace.contains("tool failed") })
    }

    @Test
    fun `an exception before the first model request is visible after reopening the database`(): Unit = runBlocking {
        newTestAgent("b", GatedLlm(), runRepository = runs, trailingPrompt = { error("snapshot failed") }).use {
            assertEquals(RunEndReason.FAILED, it.runAndAwait().reason)
        }
        val reopened = AgentRunRepository(openDatabase(dir.resolve("test.db").toString()))
        val run = reopened.latest("b").single()
        assertEquals("FAILED", run.endReason)
        assertEquals("snapshot failed", run.error?.message)
        assertNull(run.failedRequestId)
        assertNotNull(run.endedAt)
    }

    @Test
    fun `startup closes only runs left open and keeps their request identity`(): Unit = runBlocking {
        runs.begin("crashed", "c", "test-chat", Clock.System.now(), emptyList())
        assertEquals(1, runs.interruptPending())
        assertEquals(0, runs.interruptPending())
        val run = runs.latest("c").single()
        assertEquals("crashed", run.runId)
        assertEquals("INTERRUPTED", run.endReason)
    }

    @Test
    fun `stops step limits and cancellation have distinct outcomes without failures`(): Unit = runBlocking {
        val stop = object : AgentHook {
            override suspend fun beforeStep(snapshot: AgentContext.Snapshot) = PreStepDecision.Stop
        }
        newTestAgent("d", GatedLlm(), hooks = listOf(stop), runRepository = runs).use { agent ->
            assertEquals(RunEndReason.STOPPED, agent.runAndAwait().reason)
        }
        val llm = scriptedLlm { _, _ ->
            listOf(LlmOutputContent.ToolCall("call", "unknown", buildJsonObject {}))
        }
        newTestAgent("d", llm, maxSteps = 1, runRepository = runs).use { agent ->
            assertEquals(RunEndReason.MAX_STEPS, agent.runAndAwait().reason)
        }
        newTestAgent("d", GatedLlm(), runRepository = runs).use { agent ->
            val started = CompletableDeferred<Unit>()
            agent.addEventListener { if (it is AgentEvent.RequestStarted) started.complete(Unit) }
            val job = async { agent.runAndAwait() }
            withTimeout(5000) { started.await() }
            assertTrue(agent.interrupt())
            assertEquals(RunEndReason.INTERRUPTED, withTimeout(5000) { job.await() }.reason)
        }
        val rows = runs.latest("d")
        assertEquals(listOf("INTERRUPTED", "MAX_STEPS", "STOPPED"), rows.map { it.endReason })
        assertTrue(rows.all { it.error == null && it.endedAt != null })
        assertEquals(rows.drop(1), runs.latest("d", before = rows.first().id))
    }
}
