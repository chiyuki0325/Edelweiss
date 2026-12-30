package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import java.util.UUID
import kotlinx.coroutines.runBlocking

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
        AgentRegistry(database, mapOf(modelName to api)).use { registry ->
            val agent = registry.getOrCreate("demo:agent-weather:${UUID.randomUUID()}") {
                AgentSpec(modelName, "demo", tools = { listOf(weatherAgentTool) })
            }
            agent.session.append(ModelItem.of(inputMessage("user", "请调用天气工具查询沈阳现在的天气，再根据工具结果回答。")))
            println(agent.runAndAwait())
        }
    }
}

private const val DEMO_DATABASE_PATH = "./data/agent-weather-demo.db"
