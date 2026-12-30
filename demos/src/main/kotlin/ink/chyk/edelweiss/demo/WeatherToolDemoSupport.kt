package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.session.InMemorySession
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.functionCall
import ink.chyk.edelweiss.llm.responses.inputMessage
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val MAX_TOOL_ROUNDS = 5

internal suspend fun runWeatherToolDemo(
    api: LlmApi,
) {
    val session = InMemorySession("weather")
    session.append(ModelItem.of(inputMessage("user", "请调用天气工具查询沈阳现在的天气，再根据工具结果回答。")))

    repeat(MAX_TOOL_ROUNDS) { round ->
        println("=== round ${round + 1} ===")
        var completed: LlmResult? = null
        api.execute(
            LlmCall(
                input = session.context(api.config.model).input(),
                tools = listOf(weatherTool),
            ),
        ).collect { event ->
            println(event)
            if (event is LlmEvent.Completed) {
                completed = event.result
            }
        }

        val result = checkNotNull(completed) {
            "LLM stream ended without a Completed event"
        }
        session.appendOutput(api.config.model, result.output)
        val toolCalls = result.output.mapNotNull { it.functionCall() }
        if (toolCalls.isEmpty()) {
            return
        }

        toolCalls.forEach { toolCall ->
            val output = executeMockTool(toolCall)
            println("MockToolResult(callId=${toolCall.callId}, output=$output)")
            session.append(ModelItem.of(ResponseItem.FunctionCallOutput(toolCall.callId, output)))
        }
    }

    error("Model exceeded $MAX_TOOL_ROUNDS tool-call rounds")
}

private val weatherTool = LlmTool(
    name = "get_weather",
    description = "查询指定地点当前的天气。",
    parameters = buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                put(
                    "location",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "要查询的城市或地点名称。")
                    },
                )
            },
        )
        put(
            "required",
            buildJsonArray {
                add(JsonPrimitive("location"))
            },
        )
        put("additionalProperties", false)
    },
)

/**
 * 把 mock 天气查询包装成 AgentLoop 可用的工具。
 *
 * [ToolOutcome.stillWorking] 置为 true，告诉 AgentLoop 在拿到工具结果后继续下一个 step，
 * 让模型有机会根据天气结果生成最终回答。
 */
internal val weatherAgentTool: AgentTool = object : AgentTool {
    override val name: String get() = weatherTool.name
    override val description: String? get() = weatherTool.description
    override val parameters: JsonObject get() = weatherTool.parameters
    override val lane: ToolExecutionLane get() = ToolExecutionLane.PARALLEL
    override val recoveryPolicy: ToolRecoveryPolicy get() = ToolRecoveryPolicy.RETRYABLE

    override suspend fun execute(arguments: JsonElement, metadata: JsonObject): ToolOutcome =
        ToolOutcome.text(executeMockWeather(arguments), stillWorking = true)
}

private fun executeMockTool(toolCall: ResponseItem.FunctionCall): String {
    require(toolCall.name == weatherTool.name) {
        "Unknown tool: ${toolCall.name}"
    }
    return executeMockWeather(LlmJson.parseToJsonElement(toolCall.arguments))
}

private fun executeMockWeather(arguments: JsonElement): String {
    val json = arguments as? JsonObject
        ?: error("get_weather arguments must be a JSON object")
    val location = json["location"]
        ?.jsonPrimitive
        ?.contentOrNull
        ?: error("get_weather requires location")
    return mockWeather(location)
}

private fun mockWeather(location: String): String = buildJsonObject {
    put("location", location)
    put("weather", "晴")
    put("temperatureCelsius", 18)
    put("humidityPercent", 42)
    put("source", "mock")
}.toString()

internal fun readDeepSeekToken(): String {
    val credentialHome = System.getenv("CODEX_HOME")
        ?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".codex")
    val tokenFile = credentialHome.resolve("deepseek-token")
    if (Files.isRegularFile(tokenFile)) {
        Files.readString(tokenFile)
            .trim()
            .takeIf(String::isNotEmpty)
            ?.let { return it }
    }

    return requireNotNull(
        System.getenv("DEEPSEEK_API_KEY")
            ?.trim()
            ?.takeIf(String::isNotEmpty),
    ) {
        "DeepSeek credential is unavailable: set DEEPSEEK_API_KEY or write $tokenFile"
    }
}
