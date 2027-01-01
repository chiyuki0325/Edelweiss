package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.compaction.CompactionOutcome
import ink.chyk.edelweiss.agent.compaction.DestroyOnOverflowHook
import ink.chyk.edelweiss.agent.session.ItemRenderer
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.observation.chatSummaryPrefix
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.llm.responses.ContentItem.OutputText
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir

class CompactionTest {
    @TempDir lateinit var dir: Path
    private fun registry(llm: LlmApi) =
        AgentRegistry(openDatabase(dir.resolve("db").toString()), mapOf("fake" to llm))

    private fun answer(text: String) = listOf(ResponseItem.Message("assistant", listOf(OutputText(text))).toJson())
    private fun note(text: String) = ModelItem.of(inputMessage("user", text))
    private val spec = AgentCompactionSpec(480, 100, instructionPrompt = { "SUMMARIZE" }, maxAttempts = 1)

    @Test
    fun `manual compaction bypasses the trigger and keeps new arrivals outside its cutoff`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val llm = scriptedLlm { _, call ->
            assertContains(call.input.last().toString(), "SUMMARIZE")
            started.complete(Unit)
            release.await()
            answer("summary")
        }
        registry(llm).use { registry ->
            val agent = registry.getOrCreate("manual") {
                AgentSpec("fake", "room", contextWindowTokens = 2000, compaction = spec.copy(maxContextTokens = 1500))
            }
            val first = agent.session.append(note("x".repeat(1200)))
            val tail = agent.session.append(note("tail"))
            assertTrue(agent.requests.snapshot().tokens < 1500)
            withTimeout(5000) {
                val manual = async { agent.compact() }
                started.await()
                assertEquals(CompactionOutcome.BUSY, agent.compact())
                val later = agent.session.append(note("later"))
                release.complete(Unit)
                assertEquals(CompactionOutcome.COMPACTED, manual.await())
                val context = agent.session.context("fake")
                assertEquals(first.id, context.compaction?.through)
                assertEquals(listOf(tail.id, later.id), context.tail.map { it.id })
                assertEquals(CompactionOutcome.NOTHING_TO_COMPACT, agent.compact())
            }
        }
    }

    @Test
    fun `only the accepted attempt calibrates the prefix and only new records add to it`() = runBlocking {
        val llm = scriptedLlm(usage = { n ->
            if (n == 1) LlmUsage(500, 200) else LlmUsage(600, 31, cacheReadTokens = 500)
        }) { _, _ -> answer("accepted") }
        registry(llm).use { registry ->
            val agent = registry.getOrCreate("measured") {
                AgentSpec("fake", "room", hooks = { listOf(object : AgentHook {
                    override suspend fun afterLlmCall(call: LlmCall, result: LlmResult, attempt: Int) =
                        if (attempt == 0) LlmCallDecision.Retry(call) else LlmCallDecision.Accept(result)
                }) })
            }
            val start = agent.session.append(note("initial"))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertEquals(631L, agent.requests.snapshot().tokens)
            agent.session.append(note("more"))
            val next = agent.requests.snapshot()
            assertEquals(631L + TokenEstimator.estimateItem(next.call.input.last()), next.tokens)
            agent.session.compact(start.id, listOf(note("summary")))
            val changed = agent.requests.snapshot()
            assertEquals(TokenEstimator.estimateCall(changed.call), changed.tokens)
        }
    }

    @Test
    fun `input only usage leaves the output unmeasured and a hook changed request falls back to local counts`() = runBlocking {
        val llm = scriptedLlm(usage = { LlmUsage(inputTokens = 650) }) { _, _ -> answer("reply") }
        registry(llm).use { registry ->
            var modify = false
            val agent = registry.getOrCreate("partial") {
                AgentSpec("fake", "room", hooks = { listOf(object : AgentHook {
                    override suspend fun beforeLlmCall(call: LlmCall, attempt: Int) =
                        if (modify) call.copy(system = "one request only") else call
                }) })
            }
            agent.session.append(note("initial"))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            val first = agent.requests.snapshot()
            assertEquals(650L + TokenEstimator.estimateItem(first.call.input.last()), first.tokens)
            modify = true
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            val second = agent.requests.snapshot()
            assertEquals(TokenEstimator.estimateCall(second.call), second.tokens)
        }
    }

    @Test
    fun `a late model response cannot reapply usage after a concurrent compaction`() = runBlocking {
        lateinit var agent: Agent
        val llm = scriptedLlm(usage = { LlmUsage(900, 31) }) { _, _ ->
            agent.session.compact(1, listOf(note("summary")))
            answer("late")
        }
        registry(llm).use { registry ->
            agent = registry.getOrCreate("race") { AgentSpec("fake", "room") }
            agent.session.append(note("old"))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            val snapshot = agent.requests.snapshot()
            assertContains(snapshot.call.input.toString(), "late")
            assertEquals(TokenEstimator.estimateCall(snapshot.call), snapshot.tokens)
        }
    }

    @Test
    fun `custom safety limit and calibrated usage trigger blocking compaction before the next request`() = runBlocking {
        val llm = scriptedLlm(usage = { LlmUsage(550, 55) }, effectiveContextWindowPercent = 60) { _, call ->
            check(TokenEstimator.estimateCall(call) <= 600)
            if ("SUMMARIZE" in call.input.last().toString()) answer("handoff") else answer("ok")
        }
        registry(llm).use { registry ->
            val agent = registry.getOrCreate("adjusted") {
                AgentSpec("fake", "room", contextWindowTokens = 1000, compaction = spec.copy(maxContextTokens = 900))
            }
            agent.session.append(note("x".repeat(900)))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertEquals(605L, agent.requests.snapshot().tokens)
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertContains(agent.lastRequest!!.call.input.toString(), "handoff")
            assertFalse("xxxx" in agent.lastRequest!!.call.input.toString())
        }
    }

    @Test
    fun `requesting retirement leaves the current run and its replacement intact`() = runBlocking {
        registry(scriptedLlm { _, _ -> answer("finished") }).use { registry ->
            val spec = AgentSpec("fake", "room", persistent = false)
            val first = registry.getOrCreate("same") {
                spec.copy(hooks = { agent -> listOf(object : AgentHook {
                    override suspend fun onRunEnd(result: RunResult) = agent.requestClose()
                }) })
            }
            lateinit var replacement: Agent
            first.addCloseListener { replacement = registry.getOrCreate("same") { spec } }
            assertEquals(RunEndReason.COMPLETED, first.runAndAwait().reason)
            assertEquals(1, first.session.history().size)
            first.requestClose()
            assertSame(replacement, registry.find("same"))
            assertFalse(replacement.isClosing)
            replacement.requestClose()
            assertNull(registry.find("same"))
        }
    }

    @Test
    fun `only explicit overflow policy retires the instance after run settlement`() = runBlocking {
        var requests = 0
        registry(scriptedLlm { _, _ -> requests++; answer("ok") }).use { registry ->
            val ordinary = AgentSpec("fake", "room", contextWindowTokens = 100, persistent = false)
            val agent = registry.getOrCreate("vision") {
                ordinary.copy(hooks = { listOf(DestroyOnOverflowHook(it)) })
            }
            val events = mutableListOf<String>()
            agent.addEventListener { if (it is AgentEvent.RunEnded) events.add("ended") }
            agent.addCloseListener { events.add("closed") }
            agent.session.append(note("x".repeat(900)))
            assertEquals(RunEndReason.STOPPED, agent.runAndAwait().reason)
            assertEquals(listOf("ended", "closed"), events)
            assertFalse(agent.start())
            assertNull(registry.find("vision"))
            val next = registry.getOrCreate("vision") { ordinary }
            assertTrue(next.session.history().isEmpty())
            next.session.append(note("x".repeat(900)))
            assertEquals(RunEndReason.FAILED, next.runAndAwait().reason)
            assertSame(next, registry.find("vision"))
            assertEquals(0, requests)
        }
    }

    @Test
    fun `async summary survives a run and the next overflow waits without repeating observation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val summaries = AtomicInteger()
        val renders = AtomicInteger()
        val llm = scriptedLlm { _, call ->
            if ("SUMMARIZE" in call.input.last().toString()) {
                summaries.incrementAndGet()
                started.complete(Unit)
                release.await()
                answer("summary")
            } else answer("accepted")
        }
        registry(llm).use { registry ->
            var observations = 0
            val second = CompletableDeferred<Unit>()
            val agent = registry.getOrCreate("test") {
                AgentSpec("fake", "room", contextWindowTokens = 1000, compaction = spec,
                    itemRenderer = ItemRenderer { renders.incrementAndGet(); inputMessage("user", it.raw) },
                    observe = {
                        if (++observations == 1) {
                            listOf(
                                Observation(Instant.DISTANT_PAST, ApplicationItem("note", "x".repeat(2020))),
                                Observation(Instant.DISTANT_PAST, note("tail")),
                            )
                        } else {
                            it.afterCommit { second.complete(Unit) }
                            listOf(Observation(Instant.DISTANT_PAST, note("later" + "a".repeat(1000))))
                        }
                    })
            }
            withTimeout(5000) {
                assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
                started.await()
                assertEquals(CompactionOutcome.BUSY, agent.compact())
                val next = async { agent.runAndAwait() }
                second.await()
                assertFalse(next.isCompleted)
                release.complete(Unit)
                assertEquals(RunEndReason.COMPLETED, next.await().reason)
            }
            assertEquals(2, observations)
            assertEquals(1, summaries.get())
            assertEquals(1, renders.get())
            val input = agent.lastRequest!!.call.input.toString()
            for (word in listOf("summary", "tail", "accepted", "later")) assertContains(input, word)
            assertFalse("xxxx" in input)
        }
    }

    @Test
    fun `long backlog rolls summaries forward without skipping original items or moving a later rename into meta`() = runBlocking {
        val covered = mutableListOf<String>()
        val llm = scriptedLlm { _, call ->
            check(TokenEstimator.estimateCall(call) <= 800)
            val input = call.input.toString()
            covered += Regex("record[0-9]+").findAll(input).map { it.value }
            if ("SUMMARIZE" in input) answer("handoff") else answer("ok")
        }
        registry(llm).use { registry ->
            val agent = registry.getOrCreate("chat") {
                AgentSpec("fake", "room", contextWindowTokens = 1000, itemRenderer = ChatRenderer,
                    compaction = spec.copy(maxContextTokens = 800, summaryPrefix = ::chatSummaryPrefix))
            }
            agent.session.append(ApplicationItem("chat_item", """{"type":"meta","chat_id":"a","timezone":"UTC"}"""))
            agent.session.append(ApplicationItem("chat_item", """{"type":"chat_renamed","to":"first"}"""))
            for (i in 1..17) agent.session.append(note("record$i " + "b".repeat(600)))
            agent.session.append(ApplicationItem("chat_item", """{"type":"chat_renamed","to":"last"}"""))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertEquals((1..17).map { "record$it" }, covered)
            val entries = agent.session.history()
            assertTrue(entries.count { it.entry is Compaction } >= 3)
            val input = agent.lastRequest!!.call.input
            assertContains(input.first().toString(), "first")
            assertContains(input.first().toString(), "UTC")
            assertContains(input[1].toString(), "handoff")
            assertContains(input.last().toString(), "last")
        }
    }

    @Test
    fun `invalid summaries exhaust retries without advancing the cutoff and a new run can recover`() = runBlocking {
        var attempts = 0
        val llm = scriptedLlm { _, call ->
            if ("SUMMARIZE" !in call.input.last().toString()) answer("ok")
            else when (++attempts) {
                1 -> answer("")
                2 -> answer("x".repeat(3000))
                else -> answer("valid")
            }
        }
        registry(llm).use { registry ->
            val agent = registry.getOrCreate("retry") {
                AgentSpec("fake", "room", contextWindowTokens = 1000,
                    compaction = spec.copy(maxAttempts = 2, retryDelay = Duration.ZERO))
            }
            agent.session.append(listOf(note("x".repeat(2100)), note("y".repeat(1200))))
            assertEquals(RunEndReason.FAILED, agent.runAndAwait().reason)
            assertEquals(2, attempts)
            assertNull(agent.session.context("fake").compaction)
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertEquals(3, attempts)
            assertContains(agent.lastRequest!!.call.input.toString(), "valid")
        }
    }

    @Test
    fun `a tool group too large for even the summary request stays intact`() = runBlocking {
        var calls = 0
        registry(scriptedLlm { _, _ -> calls++; answer("unexpected") }).use { registry ->
            val agent = registry.getOrCreate("tool") {
                AgentSpec("fake", "room", contextWindowTokens = 1000, compaction = spec)
            }
            val session = agent.session
            session.append(ModelItem.of(ResponseItem.FunctionCall("a", "test", "{}")))
            session.append(ModelItem.of(ResponseItem.FunctionCall("b", "test", "{}")))
            for (id in listOf("b", "a")) session.append(ModelItem.of(ResponseItem.FunctionCallOutput(id, "x".repeat(1700))))
            assertEquals(RunEndReason.FAILED, agent.runAndAwait().reason)
            assertEquals(0, calls)
            assertEquals(4, session.history().size)
            assertSame(agent, registry.find("tool"))
        }
    }
}
