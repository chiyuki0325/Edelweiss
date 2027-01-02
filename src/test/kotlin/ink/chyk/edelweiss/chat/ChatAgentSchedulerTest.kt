package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.LlmCallDecision
import ink.chyk.edelweiss.agent.Observation
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmResult
import kotlinx.serialization.json.JsonArray
import ink.chyk.edelweiss.agent.WakeState
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.GatedLlm
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.config.DebounceConfig
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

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
    fun `the displayed debounce window follows extensions and clears when cancelled`() {
        var nowMs = 100_000L
        val agent = newTestAgent("chat-agent", GatedLlm()).also { agents += it }
        val config = DebounceConfig(initialDelayMs = 5_000, typingExtendMs = 4_000, maxDelayMs = 8_000)
        val scheduler = ChatAgentScheduler(agent, ChatWakeSource(config, now = { nowMs })).also { schedulers += it }
        scheduler.onMessage(ChatTrigger.Message(eventId = 1))
        assertEquals(ChatAgentScheduler.DebounceWindow(100_000, 105_000), scheduler.debounceWindow)
        nowMs += 4_500
        scheduler.onTyping(null)
        assertEquals(ChatAgentScheduler.DebounceWindow(104_500, 108_000), scheduler.debounceWindow)
        scheduler.goOffline()
        assertEquals(null, scheduler.debounceWindow)
    }

    @TempDir lateinit var dir: Path

    @Test
    fun `arrival before the deadline invalidates even a late output and observation clears the invalidation`() {
        var now = 1000L
        ChatWakeSource(debounce, now = { now }).use { source ->
            source.onMessage(ChatTrigger.Message(eventId = 11))
            source.observedThrough(11)
            source.onMessage(ChatTrigger.Message(eventId = 11))
            assertEquals(WakeState.Idle, source.state.value)
            now = 2000
            source.onMessage(ChatTrigger.Message(eventId = 12))
            now = 6001
            source.onMessage(ChatTrigger.Message(eventId = 13))
            assertFalse(source.tryAcceptOutput(discardable = true))
            source.observedThrough(12)
            assertTrue(source.tryAcceptOutput(discardable = true))
        }
    }

    @Test
    fun `editing a pending message extends only its current debounce and respects the original deadline`() {
        var now = 1000L
        val config = DebounceConfig(initialDelayMs = 5000, typingExtendMs = 4000, maxDelayMs = 8000)
        ChatWakeSource(config, now = { now }).use { wake ->
            val first = ChatTrigger.Message(eventId = 10)
            wake.onMessage(first, messageRowId = 42)
            fun waiting() = wake.state.value as WakeState.Waiting
            wake.onEdit(11, 42, discardable = true)
            assertEquals(6000L, waiting().untilMs)
            now = 4500
            wake.onEdit(12, 10, discardable = true)
            assertEquals(6000L, waiting().untilMs)
            wake.onEdit(13, 42, discardable = true)
            assertEquals(8500L, waiting().untilMs)
            now = 7000
            wake.onEdit(14, 42, discardable = true)
            assertEquals(9000L, waiting().untilMs)
            assertEquals(listOf(first), waiting().reasons)
            wake.observedThrough(10)
            wake.onEdit(15, 42, discardable = true)
            assertEquals(WakeState.Idle, wake.state.value)
            assertTrue(wake.tryAcceptOutput(discardable = true))
        }
    }

    @Test
    fun `only an unaccepted observation can be invalidated by its edits within the original deadline`() {
        var now = 1000L
        ChatWakeSource(debounce, now = { now }).use { wake ->
            wake.onMessage(ChatTrigger.Message(1, isReplied = true), 42)
            wake.observedThrough(1, setOf(42))
            wake.onEdit(2, 41, discardable = true)
            wake.onEdit(3, 42, discardable = false)
            assertEquals(WakeState.Idle, wake.state.value)
            wake.onEdit(4, 42, discardable = true)
            assertFalse(wake.tryAcceptOutput(discardable = true))
            wake.observedThrough(4)
            wake.onEdit(5, 42, discardable = true)
            assertFalse(wake.tryAcceptOutput(discardable = true))
            wake.observedThrough(5)
            now = 6001
            wake.onEdit(6, 42, discardable = true)
            assertTrue(wake.tryAcceptOutput(discardable = true))
            wake.onEdit(7, 42, discardable = true)
            assertEquals(WakeState.Idle, wake.state.value)
        }
    }

    @Test
    fun `partial observation removes only the covered wake reasons`() {
        val mention = ChatTrigger.Message(eventId = 101, isMentioned = true)
        val reply = ChatTrigger.Message(eventId = 102, isReplied = true)
        val ordinary = ChatTrigger.Message(eventId = 103)
        ChatWakeSource(debounce.copy(initialDelayMs = 5000)).use { wake ->
            wake.onMessage(reply)
            wake.onMessage(mention)
            wake.onMessage(ordinary)
            wake.observedThrough(101)
            assertEquals(WakeState.Ready(listOf(ordinary.copy(isReplied = true))), wake.state.value)
            wake.observedThrough(102)
            val waiting = wake.state.value as WakeState.Waiting
            assertEquals(listOf(ordinary), waiting.reasons)
            wake.onMessage(mention)
            assertEquals(waiting, wake.state.value)
            wake.observedThrough(103)
            assertEquals(WakeState.Idle, wake.state.value)
        }
    }

    @Test
    fun `partial observation keeps the timer but drops old reasons when it fires`() = runBlocking {
        var now = 1000L
        ChatWakeSource(debounce, now = { now }).use { wake ->
            wake.onMessage(ChatTrigger.Message(eventId = 1, isReplyToOther = true))
            val last = ChatTrigger.Message(eventId = 2)
            wake.onMessage(last)
            val waiting = wake.state.value as WakeState.Waiting
            now += 50
            wake.observedThrough(1)
            assertEquals(waiting.copy(reasons = listOf(last)), wake.state.value)
            withTimeout(5000) { while (wake.state.value is WakeState.Waiting) delay(5) }
            assertEquals(WakeState.Ready(listOf(last)), wake.state.value)
        }
    }

    @Test
    fun `debounce runs during inference and a ready message continues the same run without saving a stale call`() = runBlocking {
        val wake = ChatWakeSource(debounce)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val llm = scriptedLlm { step, _ ->
            if (step == 1) {
                entered.complete(Unit)
                release.await()
                listOf(ResponseItem.FunctionCall("stale", "send_message", "{}").toJson())
            } else {
                second.complete(Unit)
                finish.await()
                listOf(inputMessage("assistant", "fresh").toJson())
            }
        }
        AgentRegistry(openDatabase(dir.resolve("chat.db").toString()), mapOf("fake" to llm)).use { registry ->
            var cursor = 0L
            val agent = registry.getOrCreate("chat") {
                AgentSpec("fake", "chat", hooks = { listOf(StaleOutputHook(it, wake)) },
                    observe = {
                        val id = ++cursor
                        it.afterCommit { wake.observedThrough(id) }
                        listOf(Observation(Instant.DISTANT_PAST, ModelItem.of(inputMessage("user", "event-$id"))))
                    })
            }
            val ended = CompletableDeferred<AgentEvent.RunEnded>()
            val runs = CopyOnWriteArrayList<AgentEvent.RunStarted>()
            agent.addEventListener {
                if (it is AgentEvent.RunEnded) ended.complete(it)
                if (it is AgentEvent.RunStarted) runs.add(it)
            }
            ChatAgentScheduler(agent, wake).use { chat ->
                withTimeout(5000) {
                    val first = ChatTrigger.Message(isMentioned = true, eventId = 1)
                    val next = ChatTrigger.Message(eventId = 2)
                    chat.onMessage(first)
                    entered.await()
                    chat.onMessage(next)
                    assertTrue(wake.state.value is WakeState.Waiting)
                    while (wake.state.value !is WakeState.Ready) delay(5)
                    assertFalse(ended.isCompleted)
                    assertEquals(listOf(first), chat.control.snapshot().stepTriggers)
                    release.complete(Unit)
                    second.await()
                    assertEquals(listOf(first), chat.control.snapshot().runTriggers)
                    assertEquals(listOf(next), chat.control.snapshot().stepTriggers)
                    finish.complete(Unit)
                    assertEquals(RunEndReason.COMPLETED, ended.await().reason)
                    assertEquals(1, runs.size)
                    val items = agent.session.history().map { (it.entry as ModelItem).raw }
                    assertEquals(3, items.size)
                    assertFalse(items.any { "stale" in it })
                }
            }
        }
    }

    @Test
    fun `pending chat invalidates a silent decision before debounce ends unless detached or assigned`() = runBlocking {
        val agent = newTestAgent("chat", GatedLlm()).also { agents += it }
        val wake = ChatWakeSource(debounce.copy(initialDelayMs = 5000))
        val observation = ObservationSource { emptyList() }
        ChatAgentScheduler(agent, wake, observation).use { chat ->
            val hook = StaleOutputHook(agent, wake, chat::chatActive)
            val silent = ResponseItem.FunctionCall("a", "stay_silent", "{}").toJson()
            suspend fun decide() = hook.afterLlmCall(LlmCall(JsonArray(emptyList())), LlmResult(listOf(silent)), 0)
            chat.onMessage(ChatTrigger.Message(eventId = 10))
            assertTrue(wake.state.value is WakeState.Waiting)
            assertEquals(LlmCallDecision.Discard, decide())
            assertTrue(chat.control.unmountWakeSource("chat"))
            assertTrue(decide() is LlmCallDecision.Accept)
            chat.control.mountWakeSource("chat", wake)
            assertTrue(agent.unmountObservation("chat"))
            assertTrue(decide() is LlmCallDecision.Accept)
            agent.mountObservation("chat", observation)
            assertEquals(LlmCallDecision.Discard, decide())
            agent.tempStates[ASSIGNED_WORK] = true
            assertTrue(decide() is LlmCallDecision.Accept)
        }
    }

    @Test
    fun `going offline cancels the pending debounce and coming back resumes it`() = runBlocking {
        val llm = GatedLlm()
        val agent = newTestAgent("chat-agent", llm).also { agents += it }
        val scheduler = ChatAgentScheduler(agent, ChatWakeSource(debounce)).also { schedulers += it }
        val ends = CopyOnWriteArrayList<Unit>()
        agent.addEventListener { if (it is AgentEvent.RunEnded) ends += Unit }

        scheduler.onMessage(ChatTrigger.Message(eventId = 1))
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
        val scheduler = ChatAgentScheduler(agent, ChatWakeSource(debounce)).also { schedulers += it }
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<AgentEvent.RunEnded>()
        agent.addEventListener {
            if (it is AgentEvent.RunStarted) started.complete(Unit)
            if (it is AgentEvent.RunEnded) ended.complete(it)
        }

        scheduler.onMessage(ChatTrigger.Message(eventId = 1))
        withTimeout(5_000) { started.await() }
        scheduler.goOffline()
        assertEquals(RunEndReason.INTERRUPTED, withTimeout(5_000) { ended.await() }.reason)
        assertEquals(null, scheduler.debounceWindow)
    }
}
