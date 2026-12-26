package ink.chyk.edelweiss.llm.responses

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.*
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.http.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

class ResponsesApi(
    model: ModelConfig,
    transport: SseHttpTransport,
    json: Json,
    requestLog: ModelRequestLog? = null,
) : LlmApi(model, transport, json, requestLog) {
    override fun stream(
        call: LlmCall,
    ): Flow<LlmEvent> = flow {
        val text = StringBuilder()
        val refusal = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = mutableMapOf<Int, ToolCallAccumulator>()
        var usage = LlmUsage()
        var status: String? = null
        var finalOutput: JsonArray? = null
        var terminalReceived = false

        transport.post(
            url = endpoint(config, "responses"),
            timeoutSec = config.timeoutSec,
            headers = {
                append(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
            },
            body = buildRequest(config, call),
        ).collect { frame ->
            if (frame.data == "[DONE]") {
                return@collect
            }
            val event = json.parseToJsonElement(frame.data).asObjectOrNull()
                ?: return@collect
            val type = event.string("type") ?: frame.event

            when (type) {
                "response.output_item.added" -> {
                    val item = event["item"]?.asObjectOrNull() ?: return@collect
                    if (item.string("type") == "function_call") {
                        val index = event.int("output_index") ?: 0
                        val accumulator = toolCalls.getOrPut(index) {
                            ToolCallAccumulator()
                        }
                        accumulator.callId = item.string("call_id").orEmpty()
                        accumulator.name = item.string("name").orEmpty()
                        emit(
                            LlmEvent.ToolCallDelta(
                                index = index,
                                callId = accumulator.callId,
                                name = accumulator.name,
                            ),
                        )
                    }
                }

                "response.output_text.delta" -> {
                    val delta = event.string("delta").orEmpty()
                    text.append(delta)
                    emit(LlmEvent.TextDelta(delta))
                }

                "response.reasoning_summary_text.delta",
                "response.reasoning_text.delta",
                "response.reasoning.delta",
                -> {
                    val delta = event.string("delta").orEmpty()
                    reasoning.append(delta)
                    emit(LlmEvent.ReasoningDelta(delta))
                }

                "response.refusal.delta" -> {
                    val delta = event.string("delta").orEmpty()
                    refusal.append(delta)
                    emit(LlmEvent.TextDelta(delta))
                }

                "response.function_call_arguments.delta" -> {
                    val index = event.int("output_index") ?: 0
                    val delta = event.string("delta").orEmpty()
                    toolCalls.getOrPut(index) {
                        ToolCallAccumulator()
                    }.arguments.append(delta)
                    emit(
                        LlmEvent.ToolCallDelta(
                            index = index,
                            argumentsDelta = delta,
                        ),
                    )
                }

                "response.output_item.done" -> {
                    val index = event.int("output_index") ?: 0
                    val item = event["item"]?.asObjectOrNull() ?: return@collect
                    if (item.string("type") == "function_call") {
                        val accumulator = toolCalls.getOrPut(index) {
                            ToolCallAccumulator()
                        }
                        accumulator.callId = item.string("call_id").orEmpty()
                        accumulator.name = item.string("name").orEmpty()
                        item.string("arguments")?.let {
                            accumulator.arguments.clear()
                            accumulator.arguments.append(it)
                        }
                    }
                }

                "response.completed",
                "response.incomplete",
                "response.failed",
                -> {
                    val response = event["response"]?.asObjectOrNull()
                        ?: throw ResponsesStreamException(
                            "Responses API terminal event is missing response",
                        )
                    terminalReceived = true
                    status = response.string("status")
                    finalOutput = response["output"] as? JsonArray
                    response["usage"]?.asObjectOrNull()?.let {
                        usage = LlmUsage(
                            inputTokens = it.long("input_tokens") ?: 0,
                            outputTokens = it.long("output_tokens") ?: 0,
                            cacheReadTokens = it["input_tokens_details"]
                                ?.asObjectOrNull()
                                ?.long("cached_tokens"),
                        )
                    }
                    if (type == "response.failed") {
                        val error = response["error"]?.asObjectOrNull()
                        throw ResponsesStreamException(
                            error?.string("message")
                                ?: "Responses API stream failed",
                        )
                    }
                }

                "error" -> {
                    val message = event["error"]
                        ?.asObjectOrNull()
                        ?.string("message")
                        ?: event.string("message")
                    throw ResponsesStreamException(
                        message ?: "Responses API stream failed",
                    )
                }
            }
        }

        if (!terminalReceived) {
            throw ResponsesStreamException(
                "Responses API stream ended without a terminal response event",
            )
        }

        val content = finalOutput
            ?.let(::parseFinalOutput)
            ?: buildList {
                if (reasoning.isNotEmpty()) {
                    add(
                        LlmOutputContent.Reasoning(
                            sourceFormat = format,
                            text = reasoning.toString(),
                        ),
                    )
                }
                if (text.isNotEmpty()) {
                    add(LlmOutputContent.Text(text.toString()))
                }
                if (refusal.isNotEmpty()) {
                    add(LlmOutputContent.Refusal(refusal.toString()))
                }
                toolCalls.toSortedMap().values.forEach {
                    add(
                        LlmOutputContent.ToolCall(
                            callId = it.callId,
                            name = it.name,
                            arguments = json.parseArguments(it.arguments.toString()),
                        ),
                    )
                }
            }
        emit(
            LlmEvent.Completed(
                LlmResult(
                    content = content,
                    usage = usage,
                    finishReason = status,
                ),
            ),
        )
    }

    private fun buildRequest(
        model: ModelConfig,
        call: LlmCall,
    ): JsonObject = buildRequestBody(model.extraBody) {
        put("model", model.model)
        if (model.extraBody?.containsKey("store") != true) {
            put("store", false)
        }
        put(
            "input",
            buildJsonArray {
                var crossReasoningIndex = 0
                call.messages.forEach { message ->
                    when (message) {
                        is LlmMessage.Developer -> add(
                            buildJsonObject {
                                put("role", if (model.useDeveloperRole) "developer" else "user")
                                put("content", inputContentToResponsesJson(listOf(LlmInputContent.Text(message.content))))
                            },
                        )

                        is LlmMessage.User -> add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", inputContentToResponsesJson(message.content))
                            },
                        )

                        is LlmMessage.Assistant -> {
                            var contentIndex = 0
                            while (contentIndex < message.content.size) {
                                val content = message.content[contentIndex]
                                when {
                                    content is LlmOutputContent.Text ||
                                        content is LlmOutputContent.Refusal -> {
                                        val messageParts = mutableListOf<LlmOutputContent>()
                                        while (
                                            contentIndex < message.content.size &&
                                            sameAssistantMessage(
                                                first = content,
                                                next = message.content[contentIndex],
                                            )
                                        ) {
                                            messageParts += message.content[contentIndex]
                                            contentIndex++
                                        }
                                        add(assistantMessageToResponsesJson(messageParts))
                                    }

                                    content is LlmOutputContent.Reasoning -> {
                                        add(
                                            reasoningToResponsesJson(
                                                content,
                                                crossReasoningIndex++,
                                            ),
                                        )
                                        contentIndex++
                                    }

                                    content is LlmOutputContent.ToolCall -> {
                                        add(
                                            buildJsonObject {
                                                put("type", "function_call")
                                                put("call_id", content.callId)
                                                put("name", content.name)
                                                put("arguments", content.arguments.toString())
                                            },
                                        )
                                        contentIndex++
                                    }
                                }
                            }
                        }

                        is LlmMessage.ToolResult -> add(
                            buildJsonObject {
                                put("type", "function_call_output")
                                put("call_id", message.callId)
                                put(
                                    "output",
                                    if (
                                        message.content.size == 1 &&
                                        message.content.single() is LlmInputContent.Text
                                    ) {
                                        JsonPrimitive(
                                            (message.content.single() as LlmInputContent.Text).text,
                                        )
                                    } else {
                                        inputContentToResponsesJson(message.content)
                                    },
                                )
                            },
                        )
                    }
                }
            },
        )
        call.system?.let { put("instructions", it) }
        if (call.tools.isNotEmpty()) {
            put("tools", toolsAsResponsesJson(call.tools))
        }
        when (model.toolChoice) {
            ToolChoice.FORCE -> put("tool_choice", "required")
            ToolChoice.NONE -> put("tool_choice", "none")
            else -> Unit
        }
        put("stream", true)
    }

    private fun sameAssistantMessage(
        first: LlmOutputContent,
        next: LlmOutputContent,
    ): Boolean {
        if (!first.isAssistantMessagePart() || !next.isAssistantMessagePart()) {
            return false
        }
        val firstId = first.messageItemId()
        val nextId = next.messageItemId()
        return if (firstId != null || nextId != null) {
            firstId == nextId
        } else {
            first.messagePhase() == next.messagePhase()
        }
    }

    private fun assistantMessageToResponsesJson(
        parts: List<LlmOutputContent>,
    ): JsonObject {
        val first = parts.first()
        return buildJsonObject {
            put("role", "assistant")
            first.messageItemId()?.let { put("id", it) }
            first.messagePhase()?.let { put("phase", it) }
            put(
                "content",
                buildJsonArray {
                    parts.forEach {
                        add(
                            when (it) {
                                is LlmOutputContent.Text -> buildJsonObject {
                                    put("type", "output_text")
                                    put("text", it.text)
                                }

                                is LlmOutputContent.Refusal -> buildJsonObject {
                                    put("type", "refusal")
                                    put("refusal", it.refusal)
                                }

                                else -> error("Not an assistant message part")
                            },
                        )
                    }
                },
            )
        }
    }

    private fun LlmOutputContent.isAssistantMessagePart(): Boolean =
        this is LlmOutputContent.Text || this is LlmOutputContent.Refusal

    private fun LlmOutputContent.messageItemId(): String? = when (this) {
        is LlmOutputContent.Text -> messageId
        is LlmOutputContent.Refusal -> messageId
        else -> null
    }

    private fun LlmOutputContent.messagePhase(): String? = when (this) {
        is LlmOutputContent.Text -> phase
        is LlmOutputContent.Refusal -> phase
        else -> null
    }

    private fun inputContentToResponsesJson(
        content: List<LlmInputContent>,
    ): JsonArray = buildJsonArray {
        content.forEach {
            add(
                when (it) {
                    is LlmInputContent.Text -> buildJsonObject {
                        put("type", "input_text")
                        put("text", it.text)
                    }

                    is LlmInputContent.Image -> buildJsonObject {
                        put("type", "input_image")
                        put("image_url", it.url)
                        it.detail?.let { detail ->
                            put(
                                "detail",
                                when (detail) {
                                    ImageDetail.LOW -> "low"
                                    ImageDetail.HIGH -> "high"
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    private fun reasoningToResponsesJson(
        reasoning: LlmOutputContent.Reasoning,
        index: Int,
    ): JsonObject {
        if (
            reasoning.sourceFormat == ModelApiFormat.RESPONSES &&
            reasoning.opaque?.string("type") == "reasoning"
        ) {
            return reasoning.opaque
        }

        return buildJsonObject {
            put("type", "reasoning")
            put("id", "cross_reasoning_$index")
            put(
                "summary",
                buildJsonArray {
                    if (reasoning.text.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put("type", "summary_text")
                                put("text", reasoning.text)
                            },
                        )
                    }
                },
            )
            reasoning.opaqueSignature()?.let {
                put("encrypted_content", it)
            }
        }
    }

    private fun parseFinalOutput(
        output: JsonArray,
    ): List<LlmOutputContent> = output.flatMap { element ->
        val item = element.asObjectOrNull() ?: return@flatMap emptyList()
        when (item.string("type")) {
            "message" -> (item["content"] as? JsonArray)
                .orEmpty()
                .mapNotNull { blockElement ->
                    val block = blockElement.asObjectOrNull()
                        ?: return@mapNotNull null
                    when (block.string("type")) {
                        "output_text" -> block.string("text")
                            ?.let {
                                LlmOutputContent.Text(
                                    text = it,
                                    phase = item.string("phase"),
                                    messageId = item.string("id"),
                                )
                            }

                        "refusal" -> block.string("refusal")
                            ?.let {
                                LlmOutputContent.Refusal(
                                    refusal = it,
                                    phase = item.string("phase"),
                                    messageId = item.string("id"),
                                )
                            }

                        else -> null
                    }
                }

            "reasoning" -> listOf(
                LlmOutputContent.Reasoning(
                    sourceFormat = format,
                    text = item.reasoningText(),
                    opaque = item,
                ),
            )

            "function_call" -> listOf(
                LlmOutputContent.ToolCall(
                    callId = item.string("call_id").orEmpty(),
                    name = item.string("name").orEmpty(),
                    arguments = json.parseArguments(
                        item.string("arguments").orEmpty(),
                    ),
                ),
            )

            else -> emptyList()
        }
    }

    private class ToolCallAccumulator {
        var callId: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }
}

class ResponsesStreamException(
    message: String,
) : RuntimeException(message)

private fun JsonElement.asObjectOrNull(): JsonObject? =
    this as? JsonObject

private fun JsonObject.string(key: String): String? =
    get(key)
        ?.takeUnless { it is JsonNull }
        ?.jsonPrimitive
        ?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    get(key)?.jsonPrimitive?.intOrNull

private fun JsonObject.long(key: String): Long? =
    get(key)?.jsonPrimitive?.longOrNull

private fun JsonObject.reasoningText(): String {
    val content = textBlocks("content", "reasoning_text")
    return content.ifEmpty {
        textBlocks("summary", "summary_text")
    }
}

private fun JsonObject.textBlocks(
    key: String,
    type: String,
): String = (get(key) as? JsonArray)
    .orEmpty()
    .mapNotNull { element ->
        element.asObjectOrNull()
            ?.takeIf { it.string("type") == type }
            ?.string("text")
    }
    .joinToString("\n")
