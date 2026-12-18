package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.CompactableTimeline
import ink.chyk.edelweiss.agent.CompactionSession
import ink.chyk.edelweiss.agent.GatedLlm
import ink.chyk.edelweiss.agent.InMemorySequencer
import ink.chyk.edelweiss.agent.SubagentStarted
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.agent.TimelineEntry
import ink.chyk.edelweiss.agent.gatedTool
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.config.DebounceConfig
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject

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
    fun `normal message read by a later step does not schedule another debounce`() = runBlocking {
        val sequencer = InMemorySequencer()
        val appliedSeq = AtomicLong(0L)
        val timeline = fakeChatTimeline(appliedSeq)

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
            externalTimelines = listOf(timeline),
            tools = listOf(tool),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(agent, debounce).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()
        appliedSeq.set(firstSeq)
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { toolStarted.await() }

        // Step 1 ACTING 期间到达普通消息并已进投影：Step 2 会读到它。
        val secondSeq = sequencer.next()
        appliedSeq.set(secondSeq)
        scheduler.onMessage(ChatTrigger.Message(seq = secondSeq))

        releaseTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }
        delay(300.milliseconds)

        // 超过防抖窗口仍不该启动第二轮。
        assertEquals(1, ends.size)
        assertEquals(2, callCount.get())
    }

    @Test
    fun `normal message missed by projection lag still triggers a follow-up run`() = runBlocking {
        val sequencer = InMemorySequencer()
        val appliedSeq = AtomicLong(0L)
        val timeline = fakeChatTimeline(appliedSeq)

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
            externalTimelines = listOf(timeline),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(agent, debounce, interruptInFlight = false).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()
        appliedSeq.set(firstSeq)
        // 模拟第二条消息在快照占号前已经落库取号，但还没进投影器（appliedSeq 仍停在 firstSeq）。
        val laggedSeq = sequencer.next()

        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { firstSnapshotDone.await() }

        // 第一轮快照占号大于 laggedSeq，但投影水位停在 firstSeq，没读到 laggedSeq。
        releaseFirst.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        // 投影追上后才通知调度器：不能被第一轮误判为已结算，必须拉起第二轮。
        appliedSeq.set(laggedSeq)
        scheduler.onMessage(ChatTrigger.Message(seq = laggedSeq))
        withTimeout(5_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(2, callCount.get())
    }

    @Test
    fun `settled immediate trigger must not cancel an unrelated pending debounce`() = runBlocking {
        val sequencer = InMemorySequencer()
        val appliedSeq = AtomicLong(0L)
        val timeline = fakeChatTimeline(appliedSeq)
        val agent = newTestAgent(
            id = "chat-agent",
            llm = scriptedLlm { n, _ -> listOf(LlmOutputContent.Text("reply-$n")) },
            externalTimelines = listOf(timeline),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = ChatAgentScheduler(
            agent,
            DebounceConfig(initialDelayMs = 200, typingExtendMs = 200, maxDelayMs = 5_000),
        ).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        val firstSeq = sequencer.next()
        appliedSeq.set(firstSeq)
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))
        withTimeout(5_000) { while (ends.size < 1) delay(10.milliseconds) }

        // 一条尚未被任何 step 读到的普通消息进入防抖等待。
        val normalSeq = sequencer.next()
        appliedSeq.set(normalSeq)
        scheduler.onMessage(ChatTrigger.Message(seq = normalSeq))

        // 再投递一条早已被上一轮结算的 @ 消息，它必须被完全忽略，不能清掉上面的普通消息。
        scheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = firstSeq))

        withTimeout(2_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(2, ends.size)
    }

    @Test
    fun `mid-run mention seen by a later step still appears in that step's trailing prompt`() = runBlocking {
        val sequencer = InMemorySequencer()
        val appliedSeq = AtomicLong(0L)
        val timeline = fakeChatTimeline(appliedSeq)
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
            externalTimelines = listOf(timeline),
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
        appliedSeq.set(mentionSeq)
        chatScheduler.onMessage(ChatTrigger.Message(isMentioned = true, seq = mentionSeq))
        releaseTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        assertTrue(promptMentions.size >= 2)
        assertTrue(promptMentions.last(), "step 2 的 trailing prompt 里应能看到刚读到的 @ 标记")
    }

    private fun fakeChatTimeline(appliedSeq: AtomicLong): CompactableTimeline = object : CompactableTimeline {
        override val key: String = CHAT_EVENTS_TIMELINE_KEY
        override suspend fun currentEntries(): List<TimelineEntry> = emptyList()
        override suspend fun visibleWatermark(snapshotSeq: Long): Long = minOf(appliedSeq.get(), snapshotSeq - 1)
        override suspend fun prepareCompaction(after: TimelineCursor?, previousState: JsonElement?): CompactionSession =
            error("unused")
        override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) = Unit
    }
}
