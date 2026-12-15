package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.GatedLlm
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.config.DebounceConfig
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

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
}
