package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.ModelConfig
import kotlinx.serialization.json.*

/** LLM 协议与 System One 共用的 JSON 编解码器。 */
val LlmJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal fun endpoint(
    model: ModelConfig,
    path: String,
): String = "${model.apiBaseUrl.trimEnd('/')}/$path"

internal fun buildRequestBody(
    extraBody: JsonObject?,
    block: JsonObjectBuilder.() -> Unit,
): JsonObject = buildJsonObject {
    extraBody?.forEach { (key, value) -> put(key, value) }
    block()
}

internal fun toolsAsResponsesJson(tools: List<LlmTool>): JsonArray = buildJsonArray {
    tools.forEach { tool ->
        add(
            buildJsonObject {
                put("type", "function")
                put("name", tool.name)
                tool.description?.let { put("description", it) }
                put("parameters", tool.parameters)
                put("strict", false)
            },
        )
    }
}

internal fun Json.parseArguments(raw: String): JsonElement =
    runCatching { parseToJsonElement(raw) }
        .getOrElse { JsonPrimitive(raw) }
