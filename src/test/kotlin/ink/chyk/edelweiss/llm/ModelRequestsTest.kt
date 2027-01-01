package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.LlmCallDecision
import ink.chyk.edelweiss.agent.LlmEventDecision
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.persistence.ModelRequestRepository
import ink.chyk.edelweiss.llm.persistence.RequestRecord
import ink.chyk.edelweiss.llm.transport.LlmHttpException
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.io.TempDir

class ModelRequestsTest {
    @TempDir
    lateinit var directory: Path
    private val file get() = directory.resolve("requests.db").toString()
    private val db by lazy { openDatabase(file) }
    private val records by lazy { ModelRequestRepository(db) }
    private val client = HttpClient()

    @AfterTest
    fun close() {
        client.close()
    }

    private fun model(onChange: ((RequestRecord?) -> Unit)? = null, stream: () -> Flow<LlmEvent>) = object : LlmApi(
        ModelConfig(apiBaseUrl = "http://localhost", apiKey = "test", model = "demo"),
        SseHttpTransport(client), LlmJson, ModelRequestLog(db, "primary", onChange = onChange),
    ) {
        override fun stream(call: LlmCall) = stream()
    }

    @Test
    fun `a queued retry still identifies its request after another run reuses the step number`() = runBlocking {
        val llm = model { flow {
            emit(LlmEvent.Completed(LlmResult(listOf(inputMessage("assistant", "reply").toJson()), LlmUsage(), "stop")))
        } }
        val hook = object : AgentHook {
            override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int) =
                if (attempt == 0) LlmCallDecision.Retry(call) else LlmCallDecision.Accept(result)
        }
        val retries = mutableListOf<AgentEvent.RequestRetried>()
        newTestAgent("chat:a", llm, hooks = listOf(hook)).use { agent ->
            agent.addEventListener { if (it is AgentEvent.RequestRetried) retries.add(it) }
            repeat(2) { agent.runAndAwait() }
        }
        val first = retries.first()
        val row = records.latest("chat:a", seq = first.seq, attempt = first.attempt, runId = first.runId, limit = 1).single()
        assertEquals(records.latest("chat:a").last().id, row.id)
    }

    @Test
    fun `hook retries share a snapshot and retain only usage actually returned`() = runBlocking {
        var calls = 0
        val llm = model {
            flow {
                val n = calls++
                emit(LlmEvent.TextDelta("part"))
                val usage = if (n == 1) LlmUsage(100, 10, cacheReadTokens = 60) else LlmUsage(120, 12)
                emit(LlmEvent.Completed(LlmResult(listOf(inputMessage("assistant", "reply").toJson()), usage, "stop")))
            }
        }
        val hook = object : AgentHook {
            override suspend fun onLlmEvent(call: LlmCall, event: LlmEvent, attempt: Int) =
                if (attempt == 0) LlmEventDecision.AbortAndRetry(call) else LlmEventDecision.Continue
            override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int) =
                if (attempt == 1) LlmCallDecision.Retry(call) else LlmCallDecision.Accept(result)
        }
        newTestAgent("chat:a", llm, hooks = listOf(hook)).use {
            assertEquals(RunEndReason.COMPLETED, it.runAndAwait().reason)
        }
        val rows = records.latest("chat:a").reversed()
        assertEquals(listOf("RETRIED", "RETRIED", "COMPLETED"), rows.map { it.status })
        assertEquals(listOf(0, 1, 2), rows.map { it.attempt })
        assertNotNull(rows.map { it.runId }.distinct().single())
        assertNotNull(rows.map { it.seq }.distinct().single())
        assertNull(rows.first().inputTokens)
        assertEquals("stop", rows.last().finishReason)
        val buckets = records.usage(0, Long.MAX_VALUE)
        assertEquals(3L, buckets.sumOf { it.calls })
        assertEquals(2L, buckets.sumOf { it.retries })
        assertEquals(220L, buckets.sumOf { it.inputTokens })
        assertEquals(22L, buckets.sumOf { it.outputTokens })
        assertEquals(100L, buckets.sumOf { it.cacheMeasuredInputTokens })
        assertEquals(60L, buckets.sumOf { it.cacheReadTokens })
        assertEquals(1L, buckets.sumOf { it.cacheMeasuredCalls })
    }

    @Test
    fun `failed request survives restart even when no step was created`() = runBlocking {
        val llm = model {
            flow {
                throw LlmHttpException(
                    "https://example.test/?key=private", 502, 123, mapOf("Set-Cookie" to "private"), "Bad gateway test",
                )
            }
        }
        newTestAgent("chat:b", llm, runRepository = AgentRunRepository(db)).use {
            assertEquals(RunEndReason.FAILED, it.runAndAwait().reason)
            assertTrue(it.session.history().isEmpty())
        }
        val reopened = openDatabase(file)
        val row = ModelRequestRepository(reopened).latest("chat:b").single()
        val run = AgentRunRepository(reopened).latest("chat:b").single()
        assertEquals(run.runId, row.runId)
        assertEquals("FAILED", run.endReason)
        assertEquals(row.id, run.failedRequestId)
        assertNull(run.error)
        assertEquals("FAILED", row.status)
        assertEquals("primary", row.modelKey)
        assertEquals("demo", row.modelName)
        assertEquals(502, row.error?.status)
        assertEquals("Bad gateway [REDACTED]", row.error?.responseBody)
        assertFalse(row.error.toString().contains("private"))
        assertNotNull(row.endedAt)
        assertNull(row.inputTokens)
        assertEquals(row.id, records.lastFailures(listOf("chat:b"))["chat:b"]?.id)
        assertEquals(1L, records.usage(0, Long.MAX_VALUE).single().failures)
    }

    @Test
    fun `cancellation finalizes pending compaction without inventing usage`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val changes = mutableListOf<RequestRecord?>()
        val llm = model({ changes.add(it) }) { flow { started.complete(Unit); awaitCancellation() } }
        val job = launch {
            llm.execute(LlmCall(JsonArray(emptyList())), ModelRequest("chat", "agent", purpose = RequestPurpose.COMPACTION)).toList()
        }
        withTimeout(5000) { started.await() }
        val pending = records.latest().single()
        assertEquals("PENDING", pending.status)
        assertEquals(pending, changes.single())
        job.cancelAndJoin()
        val row = records.latest().single()
        assertEquals("CANCELLED", row.status)
        assertEquals(listOf(pending, row), changes.toList())
        assertEquals("COMPACTION", row.purpose)
        assertNull(row.seq)
        assertNull(row.error)
        assertNull(row.inputTokens)
    }

    @Test
    fun `only unfinished requests are marked interrupted on restart and success clears the warning`() = runBlocking {
        val log = ModelRequestLog(db, "primary")
        val request = ModelRequest("chat", "agent")
        val abandoned = log.begin(request, "demo")?.id
        val reopened = ModelRequestRepository(openDatabase(file))
        assertEquals(1, reopened.interruptPending())
        assertEquals(0, reopened.interruptPending())
        assertEquals("INTERRUPTED", reopened.lastFailures(listOf("agent"))["agent"]?.status)
        val llm = model { flow { emit(LlmEvent.Completed(LlmResult(emptyList()))) } }
        llm.execute(LlmCall(JsonArray(emptyList())), request).toList()
        assertTrue(reopened.lastFailures(listOf("agent")).isEmpty())
        assertEquals(abandoned, reopened.latest("agent", issuesOnly = true).single().id)
    }
}
