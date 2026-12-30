package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmApi
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 调度器的阻断与打断时序。
 *
 * 这几条都是「调度器改了会悄悄坏掉、坏了线上才看得出来」的行为：
 * 阻断期间攒的请求必须等解除才跑、打断后不能在没有新原因时立刻重跑。
 */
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
    fun `interrupt leaves the reason queued without rerunning`() = runBlocking {
        val agent = newAgent(GatedLlm())
        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.wake(BackgroundTaskCompleted(1))
        withTimeout(5_000) { while (agent.state.value != AgentState.REASONING) delay(10.milliseconds) }

        assertTrue(scheduler.interrupt())
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }
        delay(200.milliseconds)
        // 被掐断的那轮结算后，没有任何新原因就不该自己再起来。
        assertEquals(1, ends.size)

        scheduler.close()
    }
}
