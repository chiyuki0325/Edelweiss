package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentLoop
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.PersistentStepJournal
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.config.AppConfigLoader
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.DatabaseConfiguration
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmConfiguration
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.createLlmApi
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 用 `config.yaml` 里的默认模型跑一次 AgentContext + AgentLoop。
 *
 * 外部时间线只有一条用户消息，journal 写进独立的 demo SQLite 库，工具复用天气 demo 的 mock。
 * 这里不启动任何平台适配器，只借用 Spring 装配 LLM 传输和数据库仓库。
 */
fun main() = runBlocking {
    val config = AppConfigLoader.load()
    val modelName = config.chats.values.firstOrNull()?.model ?: "primary"
    val model = requireNotNull(config.models[modelName]) {
        "config.yaml 里没有模型 '$modelName'；先在 models.entries 下配置它"
    }

    AnnotationConfigApplicationContext().use { context ->
        context.beanFactory.registerSingleton(
            "appConfig",
            config.copy(database = DatabaseConfig(path = DEMO_DATABASE_PATH)),
        )
        context.register(LlmConfiguration::class.java, DatabaseConfiguration::class.java)
        context.refresh()

        val api = createLlmApi(
            model = model,
            transport = context.getBean(SseHttpTransport::class.java),
            json = context.getBean(Json::class.java),
        )
        println("demo database: $DEMO_DATABASE_PATH")
        runAgentWeatherDemo(
            api = api,
            repository = context.getBean(AgentStepRepository::class.java),
            modelName = model.model,
        )
    }
}

/** 和正式库分开，方便直接打开查看 demo 写入的 step。 */
private const val DEMO_DATABASE_PATH = "./data/agent-weather-demo.db"

private suspend fun runAgentWeatherDemo(
    api: LlmApi,
    repository: AgentStepRepository,
    modelName: String,
) {
    val agentId = "demo:agent-weather:${UUID.randomUUID()}"
    val journal = PersistentStepJournal(agentId, repository)

    val promptAt = Clock.System.now()
    val timeline: suspend () -> List<TimedEntry> = {
        listOf(
            DemoUserMessage(
                at = promptAt,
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
    )
    val loop = AgentLoop(
        id = agentId,
        context = context,
        llm = api,
        tools = listOf(weatherAgentTool),
    )

    check(loop.start()) { "AgentLoop 已经在运行" }
    loop.state.first { it == AgentState.IDLE }

    val steps = journal.completedSteps()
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
    override val at: Instant,
    val content: List<LlmInputContent>,
) : TimedEntry {
    override fun toMessages(): List<LlmMessage> = listOf(LlmMessage.User(content))
}

private fun render(message: LlmMessage): String = when (message) {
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
