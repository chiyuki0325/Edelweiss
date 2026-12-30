package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.subagent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.TemporaryStepJournal
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.outputItems
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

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
        emit(LlmEvent.Completed(LlmResult(listOf(LlmOutputContent.Text("ok")).outputItems())))
    }
}

/** 按调用次数（从 1 起）返回脚本化输出的假模型。 */
internal fun scriptedLlm(
    toolChoice: ToolChoice? = null,
    block: suspend (step: Int, call: LlmCall) -> List<LlmOutputContent>,
): LlmApi {
    val count = AtomicInteger(0)
    return object : LlmApi(
        config = ModelConfig(apiBaseUrl = "http://localhost", apiKey = "test", model = "fake", toolChoice = toolChoice),
        transport = SseHttpTransport(HttpClient()),
        json = Json,
    ) {
        override fun stream(call: LlmCall): Flow<LlmEvent> = flow {
            val n = count.incrementAndGet()
            emit(LlmEvent.Completed(LlmResult(block(n, call).outputItems())))
        }
    }
}

/** 执行时先触发 [started]、卡在 [release] 上再返回 `stillWorking = true` 的测试工具。 */
internal fun gatedTool(
    started: CompletableDeferred<Unit>,
    release: CompletableDeferred<Unit>,
    name: String = "wait_tool",
): AgentTool = object : AgentTool {
    override val name: String = name
    override val description: String = "waits for test gate"
    override val parameters: JsonObject = buildJsonObject {}
    override suspend fun execute(arguments: JsonElement, metadata: JsonObject): ToolOutcome {
        started.complete(Unit)
        release.await()
        return ToolOutcome.text("done", stillWorking = true)
    }
}

/** 手工装配一个测试用 agent，不经过注册表与数据库。 */
internal fun newTestAgent(
    id: String,
    llm: LlmApi,
    externalTimelines: List<Timeline> = emptyList(),
    tools: List<AgentTool> = emptyList(),
    hooks: List<AgentHook> = emptyList(),
    sequencer: Sequencer = InMemorySequencer(),
    maxSteps: Int = 4,
    runRepository: AgentRunRepository? = null,
    trailingPrompt: suspend () -> String? = { null },
): Agent {
    val agent = Agent(id, AgentSpec("fake", "test-chat"), llm.config.contextWindowTokens)
    val inbox = externalTimelines.filterIsInstance<AgentInboxTimeline>().singleOrNull()
    agent.attachSubagentSupport(inbox, null, kotlinx.coroutines.flow.emptyFlow())
    val context = AgentContext(
        restoreSources = { cutoff -> inbox?.restore(cutoff) },
        agentId = agent.id,
        externalTimelines = externalTimelines,
        journal = TemporaryStepJournal(agent.id),
        sequencer = sequencer,
        trailingPrompt = trailingPrompt,
        currentModelName = llm.config.model,
    )
    val loop = AgentLoop(
        id = agent.id,
        context = context,
        llm = llm,
        chatId = "test-chat",
        tools = tools,
        tempStates = agent.tempStates,
        hooks = hooks,
        maxSteps = maxSteps,
        runRepository = runRepository,
    )
    agent.assemble(context, loop, tools, backgroundTasks = null, compactor = null)
    return agent
}
