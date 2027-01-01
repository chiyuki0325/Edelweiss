package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmApi
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class AgentSchedulerTest {
    private val agents = mutableListOf<Agent>()

    @AfterTest
    fun tearDown() {
        agents.forEach { it.close() }
    }

    private fun newAgent(llm: LlmApi): Agent = newTestAgent("test-agent", llm).also { agents += it }

    private fun Agent.trackRunEnds(): CopyOnWriteArrayList<AgentEvent.RunEnded> =
        CopyOnWriteArrayList<AgentEvent.RunEnded>().also { events ->
            addEventListener { event -> if (event is AgentEvent.RunEnded) events += event }
        }

    @Test
    fun `hold blocks queued runs until released`() = runBlocking {
        val llm = GatedLlm()
        val agent = newAgent(llm)
        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.hold(HoldReason.OFFLINE)
        scheduler.wake(BackgroundTaskCompleted(1))
        delay(200.milliseconds)
        assertEquals(AgentState.IDLE, agent.state.value)
        assertEquals(0, ends.size)

        scheduler.release(HoldReason.OFFLINE)
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(10.milliseconds) }
        llm.gate.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        scheduler.close()
    }

    @Test
    fun `mounts are independent and an old handle cannot remove its replacement`() = runBlocking {
        val agent = newAgent(GatedLlm().also { it.gate.complete(Unit) })
        val ends = agent.trackRunEnds()
        val source = object : WakeSource {
            override val state = MutableStateFlow<WakeState>(WakeState.Idle)
        }
        AgentScheduler(agent).use { scheduler ->
            val old = agent.mountObservation("feed") { error("unmounted source") }
            val first = scheduler.mountWakeSource("feed", source)
            first.close()
            source.state.value = WakeState.Ready(listOf(BackgroundTaskCompleted(1)))
            old.close()
            val current = agent.mountObservation("feed") {
                listOf(Observation(Instant.DISTANT_PAST, ModelItem.of(inputMessage("user", "kept"))))
            }
            old.close()
            assertEquals(AgentState.IDLE, agent.state.value)
            scheduler.mountWakeSource("feed", source)
            first.close()
            withTimeout(5000) { while (ends.size < 1) delay(5) }
            current.close()
            source.state.value = WakeState.Ready(listOf(BackgroundTaskCompleted(2)))
            withTimeout(5000) { while (ends.size < 2) delay(5) }
            assertEquals(2, ends.size)
            assertEquals(3, agent.session.history().size)
            assertTrue("kept" in agent.lastRequest!!.call.input.toString())
            assertTrue(scheduler.unmountWakeSource("feed"))
        }
    }

    @Test
    fun `unmounting a notification stream also drops its pending wakeups`() = runBlocking {
        val agent = newAgent(GatedLlm())
        val notifications = MutableSharedFlow<Long>()
        AgentScheduler(agent).use { scheduler ->
            scheduler.hold(HoldReason.OFFLINE)
            val mount = scheduler.mountWakeSource("live", notifications) { BackgroundTaskCompleted(it) }
            notifications.emit(7)
            withTimeout(5000) { scheduler.changes.first { it.pending.isNotEmpty() } }
            mount.close()
            scheduler.release(HoldReason.OFFLINE)
            assertTrue(scheduler.snapshot().pending.isEmpty())
            assertEquals(AgentState.IDLE, agent.state.value)
        }
    }

    @Test
    fun `observation takes a stable snapshot in mount order`() = runBlocking {
        val agent = newAgent(GatedLlm().also { it.gate.complete(Unit) })
        val calls = mutableListOf<String>()
        agent.mountObservation("first") {
            calls.add("first")
            if (agent.unmountObservation("second")) {
                agent.mountObservation("third") {
                    calls.add("third")
                    emptyList()
                }
            }
            emptyList()
        }
        agent.mountObservation("second") {
            calls.add("second")
            emptyList()
        }
        repeat(2) { agent.runAndAwait() }
        assertEquals(listOf("first", "second", "first", "third"), calls)
    }
}
