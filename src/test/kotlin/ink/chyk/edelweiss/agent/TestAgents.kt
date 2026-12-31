package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.session.InMemorySession
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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
        emit(LlmEvent.Completed(LlmResult(listOf(inputMessage("assistant", "ok").toJson()))))
    }
}

/** 按调用次数（从 1 起）返回脚本化输出的假模型。 */
internal fun scriptedLlm(
    toolChoice: ToolChoice? = null,
    usage: (Int) -> LlmUsage = { LlmUsage() },
    effectiveContextWindowPercent: Int = 80,
    block: suspend (step: Int, call: LlmCall) -> List<JsonObject>,
): LlmApi {
    val count = AtomicInteger(0)
    return object : LlmApi(
        config = ModelConfig(
            apiBaseUrl = "http://localhost", apiKey = "test", model = "fake", toolChoice = toolChoice,
            effectiveContextWindowPercent = effectiveContextWindowPercent,
        ),
        transport = SseHttpTransport(HttpClient()),
        json = Json,
    ) {
        override fun stream(call: LlmCall): Flow<LlmEvent> = flow {
            val n = count.incrementAndGet()
            emit(LlmEvent.Completed(LlmResult(block(n, call), usage(n))))
        }
    }
}

/** 手工装配一个测试用 agent，不经过注册表与数据库。 */
internal fun newTestAgent(
    id: String,
    llm: LlmApi,
    tools: List<AgentTool> = emptyList(),
    hooks: List<AgentHook> = emptyList(),
    maxSteps: Int = 4,
    runRepository: AgentRunRepository? = null,
): Agent {
    val agent = Agent(id, AgentSpec("fake", "test-chat"), llm.config.contextWindowTokens)
    val session = InMemorySession(agent.id)
    val loop = AgentLoop(
        id = agent.id,
        session = session, systemPrompt = "test",
        llm = llm,
        chatId = "test-chat",
        tools = tools,
        tempStates = agent.tempStates,
        hooks = hooks,
        maxSteps = maxSteps,
        runRepository = runRepository,
    )
    agent.assemble(session, loop, tools, backgroundTasks = null)
    return agent
}
