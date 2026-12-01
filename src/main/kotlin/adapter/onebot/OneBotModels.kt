package ink.chyk.edelweiss.adapter.onebot

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class OneBotSegment(val type: String, val data: JsonObject)

class OneBotApiException(val action: String, val retcode: Int?, message: String) : Exception(message)

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.requiredText(key: String): String =
    requireNotNull(text(key)) { "Missing OneBot field: $key" }

internal fun oneBotSegment(type: String, vararg fields: Pair<String, String>): OneBotSegment =
    OneBotSegment(type, buildJsonObject { fields.forEach { (key, value) -> put(key, value) } })

internal val oneBotJson = Json { ignoreUnknownKeys = true }

internal fun oneBotSegments(message: JsonElement): List<OneBotSegment> = when (message) {
    is JsonArray -> oneBotJson.decodeFromJsonElement(message)
    is JsonPrimitive -> {
        require(message.isString) { "OneBot message must be an array or CQ string" }
        val source = message.content
        val segments = mutableListOf<OneBotSegment>()
        var offset = 0
        for (match in Regex("""\[CQ:([a-zA-Z0-9_]+)((?:,[^\]]*)?)]""").findAll(source)) {
            if (match.range.first > offset) {
                segments += oneBotSegment("text", "text" to decodeCq(source.substring(offset, match.range.first), false))
            }
            val fields = match.groupValues[2].removePrefix(",").split(',').filter { '=' in it }
            segments += OneBotSegment(match.groupValues[1], buildJsonObject {
                fields.forEach { field -> put(field.substringBefore('='), decodeCq(field.substringAfter('='), true)) }
            })
            offset = match.range.last + 1
        }
        if (offset < source.length) segments += oneBotSegment("text", "text" to decodeCq(source.substring(offset), false))
        segments
    }
    else -> error("Invalid OneBot message")
}

private fun decodeCq(value: String, parameter: Boolean): String =
    (if (parameter) value.replace("&#44;", ",") else value)
        .replace("&#91;", "[").replace("&#93;", "]").replace("&amp;", "&")
