package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.GatedLlm
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.gatedTool
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.subagent.SubagentStarted
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.config.DebounceConfig
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 聊天调度器的防抖时序。
 *
 * 守的是最容易退化的一条：推理中被普通消息打断后，必须等防抖到期才重跑，
 * 而不是结算那一瞬间就拉起下一轮。
 */
class ChatAgentSchedulerTest {
    private val schedulers = CopyOnWriteArrayList<ChatAgentScheduler>()
    private val agents = CopyOnWriteArrayList<ink.chyk.edelweiss.agent.Agent>()

    @AfterTest
    fun tearDown() {
        schedulers.forEach { it.close() }
        agents.forEach { it.close() }
    }

    private val debounce = DebounceConfig(initialDelayMs = 120, typingExtendMs = 120, maxDelayMs = 5_000)

    @Test
    fun `a task result read mid-run protects only assigned work`() = runBlocking {
        for (basis in TaskBasis.entries) {
            val seq = InMemorySequencer()
            val timeline = RecordTimeline<BackgroundTaskRecord>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reasoning = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val llm = scriptedLlm { step, _ ->
                if (step == 1) {
                    listOf(LlmOutputContent.ToolCall("c1", "wait_tool", buildJsonObject {}))
                } else {
                    reasoning.complete(Unit)
                    finish.await()
                    listOf(LlmOutputContent.Text("done"))
                }
            }
            val hooks = mutableListOf<AgentHook>()
            val agent = newTestAgent(
                "chat-agent", llm, externalTimelines = listOf(timeline), sequencer = seq,
                tools = listOf(gatedTool(started, release)), hooks = hooks,
            ).also { agents += it }
            hooks += AssignedWorkHook(agent)
            val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
            val ended = CompletableDeferred<RunEndReason>()
            agent.addEventListener { if (it is AgentEvent.RunEnded) ended.complete(it.reason) }

            scheduler.onMessage(ChatTrigger.Message(isMentioned = true))
            withTimeout(5000) { started.await() }
            timeline.append(
                BackgroundTaskRecord(
                    id = 1, seq = seq.next(), agentId = agent.id, toolName = "web_search",
                    status = BackgroundTaskStatus.COMPLETED,
                    startedAt = Clock.System.now(), metadata = buildJsonObject { put("task_basis", basis.wireName) },
                ),
            )
            release.complete(Unit)
            withTimeout(5000) { reasoning.await() }
            scheduler.onMessage()
            finish.complete(Unit)
            val expected = if (basis == TaskBasis.ASSIGNED) RunEndReason.COMPLETED else RunEndReason.INTERRUPTED
            assertEquals(expected, withTimeout(5000) { ended.await() })
        }
    }

    @Test
    fun `the displayed debounce window follows extensions and clears when cancelled`() {
        var nowMs = 100_000L
        val agent = newTestAgent("chat-agent", GatedLlm()).also { agents += it }
        val config = DebounceConfig(initialDelayMs = 5_000, typingExtendMs = 4_000, maxDelayMs = 8_000)
        val scheduler = ChatAgentScheduler(agent, config, now = { nowMs }).also { schedulers += it }
        scheduler.onMessage()
        assertEquals(ChatAgentScheduler.DebounceWindow(100_000, 105_000), scheduler.debounceWindow)
        nowMs += 4_500
        scheduler.onTyping()
        assertEquals(ChatAgentScheduler.DebounceWindow(104_500, 108_000), scheduler.debounceWindow)
        scheduler.goOffline()
        assertEquals(null, scheduler.debounceWindow)
    }

    @Test
    fun `interrupting a run does not restart the max debounce deadline`() = runBlocking {
        val llm = GatedLlm()
        val agent = newTestAgent("chat-agent", llm).also { agents += it }
        var nowMs = 100_000L
        val scheduler = ChatAgentScheduler(agent, debounce, now = { nowMs }).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        // 第一条消息定下 105000 的批次上限，防抖到期后拉起第一轮。
        scheduler.onMessage()
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(5.milliseconds) }

        // 推理期间（未到上限）来消息：掐断第一轮，但上限仍是最初的 105000。
        nowMs = 101_000
        scheduler.onMessage()
        withTimeout(5_000) { while (ends.isEmpty()) delay(5.milliseconds) }

        // 第二轮在防抖到期后启动；越过原上限后，新消息不该再掐断它。
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(5.milliseconds) }
        nowMs = 106_000
        scheduler.onMessage()
        delay(200.milliseconds)
        assertEquals(1, ends.size)
        assertEquals(AgentState.REASONING, agent.state.value)
    }

    @Test
    fun `message during reasoning interrupts but waits for the debounce`() = runBlocking {
        val llm = GatedLlm()
        val agent = newTestAgent("chat-agent", llm).also { agents += it }
        val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        scheduler.onMessage()
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(5.milliseconds) }
        assertEquals(0, ends.size)

        // 推理期间来了一条普通消息：应该掐断这一轮，但不要马上重跑。
        scheduler.onMessage()
        withTimeout(5_000) { while (ends.isEmpty()) delay(5.milliseconds) }
        assertEquals(1, ends.size)
        // 防抖窗口内不能重启。
        delay(40.milliseconds)
        assertEquals(1, ends.size)
        assertEquals(AgentState.IDLE, agent.state.value)

        // 防抖到期后才拉起下一轮。
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(5.milliseconds) }
    }

    @Test
    fun `going offline cancels the pending debounce and coming back resumes it`() = runBlocking {
        val llm = GatedLlm()
        val agent = newTestAgent("chat-agent", llm).also { agents += it }
        val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        scheduler.onMessage()
        // 防抖还没到期就切离线：已经在途的定时器必须被撤掉，不能到点后照样拉起。
        scheduler.goOffline()
        delay(300.milliseconds)
        assertEquals(AgentState.IDLE, agent.state.value)
        assertEquals(0, ends.size)

        // 回到在线，攒下的消息重新进入防抖，到期后正常拉起。
        scheduler.goOnline()
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(5.milliseconds) }
    }

    @Test
    fun `offline stops a chat reply when the timer has already fired`() = runBlocking {
        val agent = newTestAgent("chat-agent", GatedLlm()).also { agents += it }
        val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<AgentEvent.RunEnded>()
        agent.addEventListener {
            if (it is AgentEvent.RunStarted) started.complete(Unit)
            if (it is AgentEvent.RunEnded) ended.complete(it)
        }

        scheduler.onMessage()
        withTimeout(5_000) { started.await() }
        scheduler.goOffline()
        assertEquals(RunEndReason.INTERRUPTED, withTimeout(5_000) { ended.await() }.reason)
        assertEquals(null, scheduler.debounceWindow)
    }

    @Test
    fun `normal message read by a later step does not schedule another debounce`() = runBlocking {
        val sequencer = InMemorySequencer()

        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val tool = gatedTool(toolStarted, releaseTool)
        val callCount = AtomicInteger(0)
        val llm = scriptedLlm { n, _ ->
            callCount.set(n)
            if (n == 1) {
                listOf(LlmOutputContent.ToolCall("c1", "wait_tool", buildJsonObject {}))
            } else {
                listOf(LlmOutputContent.Text("done"))
            }
        }
        val agent = newTestAgent(
            id = "chat-agent",
            llm = llm,
            tools = listOf(tool),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { toolStarted.await() }

        // Step 1 ACTING 期间到达普通消息并已进投影：Step 2 会读到它。
        val secondSeq = sequencer.next()
        scheduler.onMessage(ChatTrigger.Message(seq = secondSeq))

        releaseTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }
        delay(300.milliseconds)

        // 超过防抖窗口仍不该启动第二轮。
        assertEquals(1, ends.size)
        assertEquals(2, callCount.get())
    }

    @Test
    fun `a message arriving after the snapshot still triggers a follow-up run`() = runBlocking {
        val sequencer = InMemorySequencer()

        val firstSnapshotDone = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)
        val llm = scriptedLlm { n, _ ->
            callCount.set(n)
            if (n == 1) {
                firstSnapshotDone.complete(Unit)
                releaseFirst.await()
            }
            listOf(LlmOutputContent.Text("reply-$n"))
        }
        val agent = newTestAgent(
            id = "chat-agent",
            llm = llm,
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(agent, debounce, interruptInFlight = false).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()

        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { firstSnapshotDone.await() }

        scheduler.onMessage(ChatTrigger.Message(seq = sequencer.next()))
        releaseFirst.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        withTimeout(5_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(2, callCount.get())
    }

    @Test
    fun `settled immediate trigger must not cancel an unrelated pending debounce`() = runBlocking {
        val sequencer = InMemorySequencer()
        val agent = newTestAgent(
            id = "chat-agent",
            llm = scriptedLlm { n, _ -> listOf(LlmOutputContent.Text("reply-$n")) },
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(
            agent,
            DebounceConfig(initialDelayMs = 200, typingExtendMs = 200, maxDelayMs = 5_000),
        ).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { while (ends.size < 1) delay(10.milliseconds) }

        // 一条尚未被任何 step 读到的普通消息进入防抖等待。
        val normalSeq = sequencer.next()
        scheduler.onMessage(ChatTrigger.Message(seq = normalSeq))

        // 再投递一条早已被上一轮结算的 @ 消息，它必须被完全忽略，不能清掉上面的普通消息。
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))

        withTimeout(2_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(2, ends.size)
    }

    @Test
    fun `mid-run mention seen by a later step still appears in that step's trailing prompt`() = runBlocking {
        val sequencer = InMemorySequencer()
        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val tool = gatedTool(toolStarted, releaseTool)
        val llm = scriptedLlm { n, _ ->
            if (n == 1) {
                listOf(LlmOutputContent.ToolCall("c1", "wait_tool", buildJsonObject {}))
            } else {
                listOf(LlmOutputContent.Text("handled"))
            }
        }

        var scheduler: ChatAgentScheduler? = null
        val promptMentions = CopyOnWriteArrayList<Boolean>()
        val agent = newTestAgent(
            id = "chat-agent",
            llm = llm,
            tools = listOf(tool),
            sequencer = sequencer,
            trailingPrompt = {
                val mentioned = scheduler?.activeRunReasons.orEmpty()
                    .filterIsInstance<ChatTrigger.Message>()
                    .any { it.isMentioned }
                promptMentions += mentioned
                if (mentioned) "MENTIONED" else null
            },
        ).also { agents += it }

        val chatScheduler = ChatAgentScheduler(agent, debounce).also {
            schedulers += it
            scheduler = it
        }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        // 第一轮由非聊天原因拉起。
        chatScheduler.requestRun(SubagentStarted("x"))
        withTimeout(5_000) { toolStarted.await() }

        // ACTING 期间来一条 @：后续 step 读到它时，尾部提示词也必须看得到 @ 标记。
        val mentionSeq = sequencer.next()
        chatScheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = mentionSeq))
        releaseTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        assertTrue(promptMentions.size >= 2)
        assertTrue(promptMentions.last(), "step 2 的 trailing prompt 里应能看到刚读到的 @ 标记")
    }

    @Test
    fun `consumed triggers disappear on subsequent steps in the same run`() = runBlocking {
        val sequencer = InMemorySequencer()
        val firstToolStarted = CompletableDeferred<Unit>()
        val releaseFirstTool = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val tool = object : ink.chyk.edelweiss.agent.tool.AgentTool {
            override val name = "continue_tool"
            override val description = "continues to next step"
            override val parameters = buildJsonObject {}
            override suspend fun execute(arguments: JsonElement, metadata: JsonObject) =
                if (calls.getAndIncrement() == 0) {
                    firstToolStarted.complete(Unit)
                    releaseFirstTool.await()
                    ink.chyk.edelweiss.agent.tool.ToolOutcome.text("step-1-done", stillWorking = true)
                } else {
                    ink.chyk.edelweiss.agent.tool.ToolOutcome.text("step-2-done", stillWorking = true)
                }
        }
        val llm = scriptedLlm { n, _ ->
            if (n <= 2) {
                listOf(LlmOutputContent.ToolCall("c$n", "continue_tool", buildJsonObject {}))
            } else {
                listOf(LlmOutputContent.Text("done"))
            }
        }

        var scheduler: ChatAgentScheduler? = null
        val seenByStep = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val agent = newTestAgent(
            id = "chat-agent",
            llm = llm,
            tools = listOf(tool),
            sequencer = sequencer,
            trailingPrompt = {
                val msgs = scheduler?.activeRunReasons.orEmpty().filterIsInstance<ChatTrigger.Message>()
                seenByStep += (msgs.any { it.isReplied } to msgs.any { it.isMentioned })
                null
            },
        ).also { agents += it }

        val chatScheduler = ChatAgentScheduler(agent, debounce).also {
            schedulers += it
            scheduler = it
        }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        // Step 1 由回复触发
        chatScheduler.onMessage(ChatTrigger.Message(isReplied = true, seq = sequencer.next()))
        withTimeout(5_000) { firstToolStarted.await() }

        // Step 1 ACTING 期间新来一条 @，应只出现在 Step 2，不应残留在 Step 3
        chatScheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = sequencer.next()))
        releaseFirstTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        assertEquals(
            listOf(
                true to false,
                false to true,
                false to false,
            ),
            seenByStep.toList(),
        )
    }
}
