package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject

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

    @Test
    fun `message read by a later step of the same run does not trigger a second run`() = runBlocking {
        val sequencer = InMemorySequencer()
        val store = InMemoryAgentMailboxStore(sequencer)
        val mailbox = AgentMailbox("holder", store)
        val childId = store.insertTask("holder", "initial task")
        mailbox.addChild(childId)

        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val tool = gatedTool(toolStarted, releaseTool)
        val callCount = AtomicInteger(0)
        val llm = scriptedLlm { n, _ ->
            callCount.set(n)
            if (n == 1) {
                listOf(LlmOutputContent.ToolCall("c1", "wait_tool", buildJsonObject {}))
            } else {
                listOf(LlmOutputContent.Text("handled"))
            }
        }
        val agent = newTestAgent(
            id = "holder",
            llm = llm,
            externalTimelines = listOf(store.inbox("holder", parentId = null)),
            tools = listOf(tool),
            hooks = listOf(SubagentMailboxReadHook(mailbox)),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.requestRun(SubagentStarted("holder"))
        withTimeout(5_000) { toolStarted.await() }

        // Step 1 正在 ACTING 时子代理回信：Step 2 的 snapshot 会读到它。
        val reply = mailbox.post(childId, AgentMessageType.RESULT, "subagent answer")
        assertTrue(mailbox.hasUnreadArrivals)
        scheduler.requestRun(AgentMessageArrived(reply.id, reply.seq))

        releaseTool.complete(Unit)
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }
        delay(200.milliseconds)

        // Step 2 已经读完并正常结算：不该再拉起第二轮，且信箱已读水位同步推进。
        assertEquals(1, ends.size)
        assertEquals(2, callCount.get())
        assertFalse(mailbox.hasUnreadArrivals)

        // 结算后迟到的异步流重复唤醒同样不该再拉起。
        scheduler.requestRun(AgentMessageArrived(reply.id, reply.seq))
        delay(150.milliseconds)
        assertEquals(1, ends.size)

        scheduler.close()
    }

    @Test
    fun `message arriving after the last step snapshot still triggers a second run`() = runBlocking {
        val sequencer = InMemorySequencer()
        val store = InMemoryAgentMailboxStore(sequencer)
        val mailbox = AgentMailbox("holder", store)
        val childId = store.insertTask("holder", "initial task")
        mailbox.addChild(childId)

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
            id = "holder",
            llm = llm,
            externalTimelines = listOf(store.inbox("holder", parentId = null)),
            hooks = listOf(SubagentMailboxReadHook(mailbox)),
            sequencer = sequencer,
        ).also { agents += it }

        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.requestRun(SubagentStarted("holder"))
        withTimeout(5_000) { firstSnapshotDone.await() }

        // 快照占号之后才到达的消息：第一轮看不到它，结算后必须拉起第二轮。
        val reply = mailbox.post(childId, AgentMessageType.RESULT, "late answer")
        scheduler.requestRun(AgentMessageArrived(reply.id, reply.seq))
        releaseFirst.complete(Unit)

        withTimeout(5_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(2, callCount.get())
        assertFalse(mailbox.hasUnreadArrivals)

        scheduler.close()
    }

    @Test
    fun `MAX_STEPS after reading a message keeps the pending wake and the unread watermark`() = runBlocking {
        val sequencer = InMemorySequencer()
        val store = InMemoryAgentMailboxStore(sequencer)
        val mailbox = AgentMailbox("holder", store)
        val childId = store.insertTask("holder", "initial task")
        mailbox.addChild(childId)

        val toolStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val tool = object : AgentTool {
            override val name = "wait_tool"
            override val description = "waits"
            override val parameters = buildJsonObject {}
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonElement): ToolOutcome {
                if (calls.getAndIncrement() == 0) {
                    toolStarted.complete(Unit)
                    releaseFirst.await()
                }
                return ToolOutcome.text("still working", stillWorking = true)
            }
        }
        val llm = scriptedLlm { _, _ ->
            listOf(LlmOutputContent.ToolCall("c1", "wait_tool", buildJsonObject {}))
        }
        val agent = newTestAgent(
            id = "holder",
            llm = llm,
            externalTimelines = listOf(store.inbox("holder", parentId = null)),
            tools = listOf(tool),
            hooks = listOf(SubagentMailboxReadHook(mailbox)),
            sequencer = sequencer,
            maxSteps = 2,
        ).also { agents += it }

        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.requestRun(SubagentStarted("holder"))
        withTimeout(5_000) { toolStarted.await() }
        val message = mailbox.post(childId, AgentMessageType.RESULT, "mid-run")
        scheduler.requestRun(AgentMessageArrived(message.id, message.seq))
        releaseFirst.complete(Unit)

        // 第一轮最高到 MAX_STEPS；它不提交水位，pending 唤醒和未读状态都保留。
        withTimeout(5_000) { while (ends.size < 1) delay(10.milliseconds) }
        assertEquals(RunEndReason.MAX_STEPS, ends[0].reason)
        assertTrue(mailbox.hasUnreadArrivals)

        // 保留的 pending 触发会把下一轮拉起来。
        withTimeout(5_000) { while (ends.size < 2) delay(10.milliseconds) }
        assertEquals(RunEndReason.MAX_STEPS, ends[1].reason)

        scheduler.close()
    }

    @Test
    fun `mailbox hook without a mailbox timeline must not guess that mail was read`() = runBlocking {
        val sequencer = InMemorySequencer()
        val store = InMemoryAgentMailboxStore(sequencer)
        val mailbox = AgentMailbox("holder", store)
        val childId = store.insertTask("holder", "initial task")
        mailbox.addChild(childId)
        val message = mailbox.post(childId, AgentMessageType.RESULT, "never rendered")

        // 故意不接入收件箱时间线：消息不在上下文里，不能被当成已读。
        val agent = newTestAgent(
            id = "holder",
            llm = scriptedLlm { _, _ -> listOf(LlmOutputContent.Text("done")) },
            externalTimelines = emptyList(),
            hooks = listOf(SubagentMailboxReadHook(mailbox)),
            sequencer = sequencer,
            maxSteps = 2,
        ).also { agents += it }

        val scheduler = AgentScheduler(agent)
        val ends = agent.trackRunEnds()

        scheduler.requestRun(SubagentStarted("holder"))
        withTimeout(5_000) { while (ends.isEmpty()) delay(10.milliseconds) }

        assertTrue(mailbox.hasUnreadArrivals, "未进入上下文的消息 (seq=${message.seq}) 不应被标记为已读")
        scheduler.close()
    }
}
