package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentLoop
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.TemporaryStates
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.PersistentStepJournal
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.agent.timeline.RecordTimeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * 用 `config.yaml` 里的默认模型跑一次 AgentContext + AgentLoop。
 *
 * 外部时间线只有一条用户消息，journal 写进独立的 demo SQLite 库，工具复用天气 demo 的 mock。
 */
fun main() = runBlocking {
    val config = AppConfig.load()
    val modelName = config.chats.values.firstOrNull()?.model ?: "primary"
    val model = requireNotNull(config.models[modelName]) {
        "config.yaml 里没有模型 '$modelName'；先在 models.entries 下配置它"
    }

    llmHttpClient(proxy = model.proxy).use { httpClient ->
        val database = openDatabase(DEMO_DATABASE_PATH)
        val api = LlmApi.from(
            model = model,
            transport = SseHttpTransport(httpClient),
            json = LlmJson,
        )
        println("demo database: $DEMO_DATABASE_PATH")
        val sequences = SequenceRepository(database)
        runAgentWeatherDemo(
            api = api,
            repository = AgentStepRepository(database),
            progressRepository = AgentProgressRepository(database, sequences),
            sequences = sequences,
            modelName = model.model,
        )
    }
}

/** 和正式库分开，方便直接打开查看 demo 写入的 step。 */
private const val DEMO_DATABASE_PATH = "./data/agent-weather-demo.db"

private suspend fun runAgentWeatherDemo(
    api: LlmApi,
    repository: AgentStepRepository,
    progressRepository: AgentProgressRepository,
    sequences: SequenceRepository,
    modelName: String,
) {
    val agentId = "demo:agent-weather:${UUID.randomUUID()}"
    val journal = PersistentStepJournal(agentId, repository)

    val promptSeq = sequences.next()
    val timeline = RecordTimeline<DemoUserMessage>().apply {
        append(
            DemoUserMessage(
                seq = promptSeq,
                content = listOf(
                    LlmInputContent.Text("请调用天气工具查询沈阳现在的天气，再根据工具结果回答。"),
                ),
            ),
        )
    }
    val context = AgentContext(
        agentId = agentId,
        externalTimelines = listOf(timeline),
        journal = journal,
        sequencer = sequences,
        progress = progressRepository,
        currentModelName = api.config.model,
    )
    val loop = AgentLoop(
        id = agentId,
        context = context,
        llm = api,
        chatId = "demo",
        tools = listOf(weatherAgentTool),
        tempStates = TemporaryStates(),
    )

    check(loop.start()) { "AgentLoop 已经在运行" }
    loop.state.first { it == AgentState.IDLE }

    val steps = journal.entries()
    check(steps.isNotEmpty()) {
        "AgentLoop 没有产生 completed step；模型请求可能失败了，检查日志"
    }

    println("=== agent=$agentId model=$modelName ===")
    for (step in steps) {
        println(
            "step id=${step.id} status=${step.status} " +
                    "startedAt=${step.stepStartedAt} committedAt=${step.committedAt}",
        )
        for (message in step.toMessages()) {
            println("  ${render(message)}")
        }
    }
}

/** 外部时间线里的一条用户消息；只用于这个 demo。 */
private data class DemoUserMessage(
    override val seq: Long,
    val content: List<LlmInputContent>,
) : TimelineEntry {
    override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOf(LlmMessage.User(content))
}

private fun render(message: LlmMessage): String = when (message) {
    is LlmMessage.Developer -> "developer: ${message.content}"
    is LlmMessage.User -> "user: ${renderInput(message.content)}"
    is LlmMessage.Assistant -> "assistant: " + message.content.joinToString { content ->
        when (content) {
            is LlmOutputContent.Text -> content.text
            is LlmOutputContent.Refusal -> "refusal: ${content.refusal}"
            is LlmOutputContent.Reasoning -> "[reasoning ${content.text.length} chars]"
            is LlmOutputContent.ToolCall -> "toolCall ${content.name}(${content.arguments})"
        }
    }

    is LlmMessage.ToolResult -> "toolResult ${message.callId}: ${renderInput(message.content)}"
}

private fun renderInput(content: List<LlmInputContent>): String = content.joinToString { item ->
    when (item) {
        is LlmInputContent.Text -> item.text
        is LlmInputContent.Image -> "[image ${item.url}]"
    }
}
