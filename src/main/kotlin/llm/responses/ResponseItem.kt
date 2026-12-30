package ink.chyk.edelweiss.llm.responses

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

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
