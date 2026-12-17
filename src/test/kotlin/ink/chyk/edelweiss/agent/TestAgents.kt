package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

/**
 * 调度器测试用的假模型：每次运行都卡在 [gate] 上，直到测试放行才结束。
 *
 * 让 agent 稳定地停在 [AgentState.REASONING]，才能构造「运行中来了消息」这类时序。
 */
internal class GatedLlm : LlmApi(
    config = ModelConfig(apiBaseUrl = "http://localhost", apiKey = "test", model = "fake"),
    transport = SseHttpTransport(HttpClient()),
    json = Json,
) {
    val gate = CompletableDeferred<Unit>()

    override fun stream(call: LlmCall): Flow<LlmEvent> = flow {
        gate.await()
        emit(LlmEvent.Completed(LlmResult(listOf(LlmOutputContent.Text("ok")))))
    }
}

/** 手工装配一个只带 journal 的 agent，不经过注册表与数据库。 */
internal fun newTestAgent(id: String, llm: LlmApi): Agent {
    val agent = Agent(id)
    val nextSeq = AtomicLong(0L)
    val context = AgentContext(
        agentId = agent.id,
        externalTimelines = emptyList(),
        journal = TemporaryStepJournal(agent.id),
        sequencer = { nextSeq.incrementAndGet() },
        currentModelName = llm.config.model,
    )
    val loop = AgentLoop(
        id = agent.id,
        context = context,
        llm = llm,
        tools = emptyList(),
        tempStates = agent.tempStates,
        maxSteps = 4,
    )
    agent.assemble(context, loop, emptyList(), backgroundTasks = null, compactor = null)
    return agent
}
