package ink.chyk.edelweiss.llm.responses

import ink.chyk.edelweiss.llm.LlmJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** 业务代码按需读取的 Responses 字段。完整的协议内容由 Session 保留。 */
@Serializable
sealed interface ResponseItem {
    @Serializable
    @SerialName("message")
    data class Message(
        val role: String,
        val content: List<ContentItem>,
        val id: String? = null,
        val phase: String? = null,
    ) : ResponseItem

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(
        val id: String? = null,
        val summary: JsonArray? = null,
        @SerialName("encrypted_content") val encryptedContent: String? = null,
    ) : ResponseItem

    @Serializable
    @SerialName("function_call")
    data class FunctionCall(
        @SerialName("call_id") val callId: String,
        val name: String,
        val arguments: String,
        val id: String? = null,
    ) : ResponseItem

    @Serializable
    @SerialName("function_call_output")
    data class FunctionCallOutput(
        @SerialName("call_id") val callId: String,
        val output: JsonElement,
    ) : ResponseItem {
        constructor(callId: String, text: String) : this(callId, JsonPrimitive(text))
    }
}

@Serializable
sealed interface ContentItem {
    @Serializable
    @SerialName("input_text")
    data class InputText(val text: String) : ContentItem

    @Serializable
    @SerialName("input_image")
    data class InputImage(
        @SerialName("image_url") val imageUrl: String? = null,
        @SerialName("file_id") val fileId: String? = null,
        val detail: String? = null,
    ) : ContentItem

    @Serializable
    @SerialName("output_text")
    data class OutputText(val text: String) : ContentItem

    @Serializable
    @SerialName("refusal")
    data class Refusal(val refusal: String) : ContentItem
}

fun ResponseItem.toJson(): JsonObject =
    LlmJson.encodeToJsonElement<ResponseItem>(this).jsonObject

fun inputMessage(role: String, text: String): ResponseItem.Message =
    ResponseItem.Message(role, listOf(ContentItem.InputText(text)))

fun JsonObject.itemType(): String? = (get("type") as? JsonPrimitive)?.content

fun JsonObject.functionCall(): ResponseItem.FunctionCall? =
    if (itemType() == "function_call") LlmJson.decodeFromJsonElement<ResponseItem.FunctionCall>(this) else null

fun List<JsonObject>.outputText(): String = buildString {
    for (item in this@outputText) {
        if (item.itemType() != "message") continue
        for (part in item["content"] as? JsonArray ?: continue) {
            if (part is JsonObject && part.itemType() == "output_text") {
                append((part["text"] as? JsonPrimitive)?.content ?: continue)
            }
        }
    }
}
