package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentLoop
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.TemporaryStepJournal
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.chat.tools.StaySilentTool
import ink.chyk.edelweiss.chat.tools.StaySilentWithReasonTool
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class PreStepCompactionTest {
    private class TextEntry(
        override val seq: Long,
        val text: String,
    ) : TimelineEntry {
        override fun toMessages(): List<LlmMessage> =
            listOf(LlmMessage.User(listOf(LlmInputContent.Text(text))))
    }

    private fun tempCompactionRepo(): AgentCompactionRepository {
        val dir = Files.createTempDirectory("edelweiss-compaction-test")
        val db = openDatabase(dir.resolve("test.db").toString())
        return AgentCompactionRepository(db)
    }

    private fun LlmCall.flattenedText(): String = messages.joinToString("\n") { message ->
        when (message) {
            is LlmMessage.Developer -> message.content
            is LlmMessage.User -> message.content.filterIsInstance<LlmInputContent.Text>().joinToString("\n") { it.text }
            is LlmMessage.Assistant -> message.content.filterIsInstance<LlmOutputContent.Text>().joinToString("\n") { it.text }
            is LlmMessage.ToolResult -> message.content.filterIsInstance<LlmInputContent.Text>().joinToString("\n") { it.text }
        }
    }

    private fun assembleAgent(
        id: String,
        llm: LlmApi,
        timeline: Timeline,
        compactionRepo: AgentCompactionRepository,
        spec: AgentCompactionSpec,
        contextWindowTokens: Long,
        sequencer: Sequencer,
    ): Agent {
        val agent = Agent(id, AgentSpec("fake", "test-chat"), contextWindowTokens)
        val context = AgentContext(
            agentId = id,
            externalTimelines = listOf(timeline),
            journal = TemporaryStepJournal(id),
            sequencer = sequencer,
            systemPrompt = "sys",
            compactionRepository = compactionRepo,
            currentModelName = llm.config.model,
        )
        val compactor = ContextCompactor(
            context = context,
            compactionLlm = llm,
            chatId = "test-chat",
            tools = emptyList(),
            spec = spec,
            instructionPrompt = { "COMPACT_NOW" },
            onEvent = agent::emitEvent,
            contextWindowTokens = contextWindowTokens,
        )
        val budgetHook = ContextBudgetHook(
            compactor = compactor,
            contextWindowTokens = contextWindowTokens,
            backgroundScope = agent.backgroundScope,
            onOverflow = {},
        )
        val loop = AgentLoop(
            id = id,
            context = context,
            llm = llm,
            chatId = "test-chat",
            tools = emptyList(),
            tempStates = agent.tempStates,
            hooks = listOf(budgetHook),
            maxSteps = 4,
        )
        agent.assemble(context, loop, emptyList(), backgroundTasks = null, compactor = compactor)
        return agent
    }

    @Test
    fun `compaction preserves tools but retries a tool call until it receives a text summary`(): Unit = runBlocking {
        val db = openDatabase(Files.createTempDirectory("edelweiss-compaction-test").resolve("test.db").toString())
        val repo = AgentCompactionRepository(db)
        val runs = AgentRunRepository(db)
        val id = "summary"
        val sequencer = InMemorySequencer()
        val timeline = RecordTimeline<TextEntry>().apply {
            append(TextEntry(sequencer.next(), "history"))
            append(TextEntry(sequencer.next(), "recent"))
        }
        val context = AgentContext(
            id, listOf(timeline), TemporaryStepJournal(id), sequencer,
            compactionRepository = repo, currentModelName = "fake",
        )
        context.snapshot()
        val tools = listOf(StaySilentTool.toLlmTool())
        val llm = scriptedLlm { attempt, call ->
            assertEquals(tools, call.tools)
            if (attempt == 1) {
                listOf(LlmOutputContent.ToolCall("1", "stay_silent", buildJsonObject {}))
            } else {
                listOf(LlmOutputContent.Text("summary"))
            }
        }
        val spec = AgentCompactionSpec(1_000, 0, maxAttempts = 2, retryDelay = Duration.ZERO)
        val compactor = ContextCompactor(context, llm, "chat", tools, spec, { "COMPACT" }, runRepository = runs)
        assertEquals(CompactionOutcome.Compacted, compactor.compactionJob(this).await())
        assertEquals("summary", repo.load(id)?.summary)
        assertEquals("validate", runs.errors(id).single().subject)
    }

    @Test
    fun `only provider FORCE uses the declared summary tool`(): Unit = runBlocking {
        val repo = tempCompactionRepo()
        val tools = listOf(StaySilentWithReasonTool.toLlmTool())
        for (choice in listOf(null) + ToolChoice.entries) {
            val id = "summary-$choice"
            val sequencer = InMemorySequencer()
            val timeline = RecordTimeline<TextEntry>().apply {
                append(TextEntry(sequencer.next(), "history"))
                append(TextEntry(sequencer.next(), "recent"))
            }
            val context = AgentContext(
                id, listOf(timeline), TemporaryStepJournal(id), sequencer,
                compactionRepository = repo, currentModelName = "fake",
            )
            context.snapshot()
            val calls = mutableListOf<LlmCall>()
            val llm = scriptedLlm(choice) { _, call ->
                calls += call
                if (choice == ToolChoice.FORCE) {
                    listOf(LlmOutputContent.ToolCall("1", "stay_silent", buildJsonObject { put("reason", "summary") }))
                } else {
                    listOf(LlmOutputContent.Text("summary"))
                }
            }
            val spec = AgentCompactionSpec(
                maxContextTokens = 1_000, workingWindowTokens = 0,
                forcedSummaryTool = ForcedSummaryTool("stay_silent", "reason"), maxAttempts = 1,
            )
            val compactor = ContextCompactor(context, llm, "chat", tools, spec, { "COMPACT" })
            assertEquals(CompactionOutcome.Compacted, compactor.compactionJob(this).await(), id)
            assertEquals("summary", repo.load(id)?.summary)
            val call = calls.single()
            assertEquals(tools, call.tools)
            assertEquals(choice == ToolChoice.FORCE, call.flattenedText().contains("stay_silent"), id)
        }
    }

    @Test
    fun `FORCE with no reason parameter fails during assembly`() {
        val context = AgentContext(
            "chat", emptyList(), TemporaryStepJournal("chat"), InMemorySequencer(), currentModelName = "fake",
        )
        val llm = scriptedLlm(ToolChoice.FORCE) { _, _ -> error("unexpected model call") }
        val spec = AgentCompactionSpec(1_000, 0, forcedSummaryTool = ForcedSummaryTool("stay_silent", "reason"))
        val error = assertFailsWith<IllegalArgumentException> {
            ContextCompactor(context, llm, "chat", listOf(StaySilentTool.toLlmTool()), spec, { "COMPACT" })
        }
        assertTrue(error.message.orEmpty().contains("stay_silent.reason"))
    }
    }

    @Test
    fun `pre-step sync compaction trims oldest prefix beyond 80 percent model window before main call`(): Unit = runBlocking {
        val repo = tempCompactionRepo()
        val sequencer = InMemorySequencer()
        // 每条约 150 token（600 ASCII 字符），共 10 条约 1500 token；模型窗口 1000 -> 安全上限 800
        val allEntries = (1..10).map { i ->
            val seq = sequencer.next()
            TextEntry(seq, "MSG-$i " + "a".repeat(590))
        }
        val timeline = RecordTimeline<TextEntry>().apply { restore(allEntries) }

        val calls = CopyOnWriteArrayList<LlmCall>()
        val llm = scriptedLlm { _, call ->
            calls += call
            if (call.flattenedText().contains("COMPACT_NOW")) {
                listOf(LlmOutputContent.Text("SUMMARY_OF_RECENT"))
            } else {
                listOf(LlmOutputContent.Text("MAIN_REPLY"))
            }
        }

        val agent = assembleAgent(
            id = "a-trim",
            llm = llm,
            timeline = timeline,
            compactionRepo = repo,
            spec = AgentCompactionSpec(
                maxContextTokens = 400,
                workingWindowTokens = 200,
                retryDelay = Duration.ZERO,
            ),
            contextWindowTokens = 1_000,
            sequencer = sequencer,
        )

        val events = CopyOnWriteArrayList<AgentEvent>()
        agent.addEventListener { events += it }
        try {
            val result = agent.runAndAwait()
            assertEquals(RunEndReason.COMPLETED, result.reason)
            assertEquals(2, calls.size, "应先做 1 次前置压缩，再发 1 次主请求")

            val compactionText = calls[0].flattenedText()
            assertTrue(compactionText.contains("COMPACT_NOW"))
            assertTrue(compactionText.contains("<history-trimmed>"), "超窗时压缩请求应带断层提示")
            assertFalse(compactionText.contains("MSG-1 "), "最老的远古消息应被掐头跳过")
            assertTrue(compactionText.contains("MSG-8 "), "保留段内较近的前缀消息应进入摘要")
            assertFalse(compactionText.contains("MSG-10 "), "workingWindow 内的最新消息不应进摘要")

            val mainText = calls[1].flattenedText()
            val request = assertNotNull(agent.lastRequest)
            assertEquals(calls[0], events.filterIsInstance<AgentEvent.CompactionStarted>().single().call)
            val completed = events.filterIsInstance<AgentEvent.CompactionCompleted>().single()
            assertEquals(request.snapshot.checkpoint, completed.checkpoint)
            assertEquals(allEntries, completed.history.entries, "整理者应拿到压缩前的完整快照，包含被截掉的开头和保留窗口")
            assertEquals(calls[1], request.call)
            assertEquals("SUMMARY_OF_RECENT", request.snapshot.checkpoint?.summary)
            assertEquals(timeline.entries(), request.snapshot.entries)
            assertTrue(mainText.contains("SUMMARY_OF_RECENT"), "主请求应看到新摘要")
            assertTrue(mainText.contains("MSG-10 "), "主请求应看到 workingWindow 内的最新消息")
            assertFalse(mainText.contains("MSG-1 "), "主请求不应再看到被压掉的旧消息")
            assertTrue(
                TokenEstimator.estimateContext(calls[1].system, calls[1].messages) <= safeContextWindow(1_000),
                "刷新后的主请求必须落在模型安全窗口内",
            )
            assertNotNull(repo.load("a-trim"))
        } finally {
            agent.close()
        }
    }

    @Test
    fun `medium backlog above maxContextTokens but below 80 percent real window runs without trimming`() = runBlocking {
        val repo = tempCompactionRepo()
        val sequencer = InMemorySequencer()
        // 5 条共约 750 token：超过 maxContextTokens(400)，但低于模型 2000 窗口的 80%(1600)
        val allEntries = (1..5).map { i ->
            val seq = sequencer.next()
            TextEntry(seq, "MSG-$i " + "b".repeat(590))
        }
        val timeline = RecordTimeline<TextEntry>().apply { restore(allEntries) }

        val calls = CopyOnWriteArrayList<LlmCall>()
        val compacted = CompletableDeferred<Unit>()
        val llm = scriptedLlm { _, call ->
            calls += call
            if (call.flattenedText().contains("COMPACT_NOW")) {
                compacted.complete(Unit)
                listOf(LlmOutputContent.Text("FULL_SUMMARY"))
            } else {
                listOf(LlmOutputContent.Text("MAIN_OK"))
            }
        }

        val agent = assembleAgent(
            id = "a-medium",
            llm = llm,
            timeline = timeline,
            compactionRepo = repo,
            spec = AgentCompactionSpec(
                maxContextTokens = 400,
                workingWindowTokens = 100,
                retryDelay = Duration.ZERO,
            ),
            contextWindowTokens = 2_000,
            sequencer = sequencer,
        )

        try {
            val result = agent.runAndAwait()
            assertEquals(RunEndReason.COMPLETED, result.reason)
            withTimeout(5_000) { compacted.await() }
            withTimeout(5_000) {
                while (repo.load("a-medium") == null) delay(10.milliseconds)
            }

            assertEquals(2, calls.size)
            assertFalse(calls[0].flattenedText().contains("COMPACT_NOW"))
            assertTrue(calls[0].flattenedText().contains("MSG-1 "))
            assertTrue(calls[0].flattenedText().contains("MSG-5 "))

            val compactionText = calls[1].flattenedText()
            assertTrue(compactionText.contains("COMPACT_NOW"))
            assertFalse(compactionText.contains("<history-trimmed>"))
            assertTrue(compactionText.contains("MSG-1 "))
            assertTrue(compactionText.contains("MSG-4 "))
            assertFalse(compactionText.contains("MAIN_OK"), "刚完成的 step 还没被下一份快照读到")
        } finally {
            agent.close()
        }
    }

    @Test
    fun `interrupting run while awaiting pre-step compaction keeps background compaction alive`() = runBlocking {
        val repo = tempCompactionRepo()
        val sequencer = InMemorySequencer()
        val allEntries = (1..8).map { i ->
            val seq = sequencer.next()
            TextEntry(seq, "MSG-$i " + "d".repeat(590))
        }
        val timeline = RecordTimeline<TextEntry>().apply { restore(allEntries) }

        val compactionStarted = CompletableDeferred<Unit>()
        val releaseCompaction = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<LlmCall>()
        val llm = scriptedLlm { _, call ->
            calls += call
            if (call.flattenedText().contains("COMPACT_NOW")) {
                compactionStarted.complete(Unit)
                releaseCompaction.await()
                listOf(LlmOutputContent.Text("BG_SUMMARY"))
            } else {
                listOf(LlmOutputContent.Text("MAIN_AFTER_INTERRUPT"))
            }
        }

        val agent = assembleAgent(
            id = "a-interrupt",
            llm = llm,
            timeline = timeline,
            compactionRepo = repo,
            spec = AgentCompactionSpec(
                maxContextTokens = 400,
                workingWindowTokens = 100,
                retryDelay = Duration.ZERO,
            ),
            contextWindowTokens = 1_000,
            sequencer = sequencer,
        )

        try {
            val firstRun = launch {
                val r = agent.runAndAwait()
                assertEquals(RunEndReason.INTERRUPTED, r.reason)
            }
            withTimeout(5_000) { compactionStarted.await() }
            assertTrue(agent.interrupt(), "等待前置压缩期间应处于 REASONING 并允许打断")
            firstRun.join()
            assertNull(agent.lastRequest)

            val secondRun = launch {
                val r = agent.runAndAwait()
                assertEquals(RunEndReason.COMPLETED, r.reason)
            }
            delay(30.milliseconds)
            releaseCompaction.complete(Unit)
            secondRun.join()

            assertEquals(1, calls.count { it.flattenedText().contains("COMPACT_NOW") }, "压缩只应执行一次")
            assertEquals(1, calls.count { !it.flattenedText().contains("COMPACT_NOW") })
            assertTrue(calls.last().flattenedText().contains("BG_SUMMARY"))
        } finally {
            agent.close()
        }
    }

    @Test
    fun `re-checks snapshot after pre-step compaction when new flood arrives mid-compaction`() = runBlocking {
        val repo = tempCompactionRepo()
        val sequencer = InMemorySequencer()
        val allEntries = mutableListOf<TextEntry>()
        repeat(8) { i ->
            val seq = sequencer.next()
            allEntries += TextEntry(seq, "WAVE1-$i " + "e".repeat(590))
        }
        val timeline = RecordTimeline<TextEntry>().apply { restore(allEntries) }

        val calls = CopyOnWriteArrayList<LlmCall>()
        var compactions = 0
        val llm = scriptedLlm { _, call ->
            calls += call
            if (call.flattenedText().contains("COMPACT_NOW")) {
                compactions++
                if (compactions == 1) {
                    // 第一次压缩期间又涌进一批超窗消息，逼迫刷新后再次复查并触发第二次压缩
                    repeat(8) { i ->
                        val seq = sequencer.next()
                        timeline.append(TextEntry(seq, "WAVE2-$i " + "f".repeat(590)))
                    }
                }
                listOf(LlmOutputContent.Text("SUMMARY_ROUND_$compactions"))
            } else {
                listOf(LlmOutputContent.Text("MAIN_OK"))
            }
        }

        val agent = assembleAgent(
            id = "a-flood",
            llm = llm,
            timeline = timeline,
            compactionRepo = repo,
            spec = AgentCompactionSpec(
                maxContextTokens = 400,
                workingWindowTokens = 100,
                retryDelay = Duration.ZERO,
            ),
            contextWindowTokens = 1_000,
            sequencer = sequencer,
        )

        try {
            val result = agent.runAndAwait()
            assertEquals(RunEndReason.COMPLETED, result.reason)
            assertEquals(2, compactions, "压缩期间再次超窗应循环复查并压第二轮")
            assertEquals(3, calls.size)
            val mainCall = calls.last()
            assertTrue(mainCall.flattenedText().contains("SUMMARY_ROUND_2"))
            assertTrue(
                TokenEstimator.estimateContext(mainCall.system, mainCall.messages) <= safeContextWindow(1_000),
                "最终发出的主请求必须落在模型安全窗口内",
            )
        } finally {
            agent.close()
        }
    }

    @Test
    fun `working window stops before a giant second-newest entry that would exceed safe model window`() = runBlocking {
        val repo = tempCompactionRepo()
        val sequencer = InMemorySequencer()
        // 倒数第二条约 850 token（超 safeWindow=800），最新一条约 100 token（未超 workingWindow=200）
        val seq1 = sequencer.next()
        val seq2 = sequencer.next()
        val allEntries = listOf(
            TextEntry(seq1, "GIANT-PREV " + "g".repeat(3390)),
            TextEntry(seq2, "LATEST-SMALL " + "h".repeat(380)),
        )
        val timeline = RecordTimeline<TextEntry>().apply { restore(allEntries) }

        val calls = CopyOnWriteArrayList<LlmCall>()
        val llm = scriptedLlm { _, call ->
            calls += call
            if (call.flattenedText().contains("COMPACT_NOW")) {
                listOf(LlmOutputContent.Text("SUMMARY_WITHOUT_GIANT"))
            } else {
                listOf(LlmOutputContent.Text("MAIN_OK"))
            }
        }

        val agent = assembleAgent(
            id = "a-giant-working",
            llm = llm,
            timeline = timeline,
            compactionRepo = repo,
            spec = AgentCompactionSpec(
                maxContextTokens = 400,
                workingWindowTokens = 200,
                retryDelay = Duration.ZERO,
            ),
            contextWindowTokens = 1_000,
            sequencer = sequencer,
        )

        try {
            val result = agent.runAndAwait()
            assertEquals(RunEndReason.COMPLETED, result.reason)
            assertEquals(2, calls.size)
            val mainCall = calls[1]
            assertTrue(mainCall.flattenedText().contains("SUMMARY_WITHOUT_GIANT"))
            assertTrue(mainCall.flattenedText().contains("LATEST-SMALL"))
            assertFalse(mainCall.flattenedText().contains("GIANT-PREV"), "倒数第二条超大条目不应卡在保留窗口里")
            assertTrue(
                TokenEstimator.estimateContext(mainCall.system, mainCall.messages) <= safeContextWindow(1_000),
            )
        } finally {
            agent.close()
        }
    }
}
