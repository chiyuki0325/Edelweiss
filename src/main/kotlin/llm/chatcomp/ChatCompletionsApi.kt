package ink.chyk.edelweiss.llm.chatcomp

import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.*
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.http.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.*

class ChatCompletionsApi(
    model: ModelConfig,
    transport: SseHttpTransport,
    json: Json,
    requestLog: ModelRequestLog? = null,
) : LlmApi(model, transport, json, requestLog) {
    override fun stream(
        call: LlmCall,
    ): Flow<LlmEvent> = flow {
        val requestBody = buildRequest(config, call)
        val text = StringBuilder()
        val refusal = StringBuilder()
        val reasoning = StringBuilder()
        var reasoningOpaque: String? = null
        val toolCalls = mutableMapOf<Int, ToolCallAccumulator>()
        var done = false
        var finishReason: String? = null
        var usage = LlmUsage()

        transport.post(
            url = endpoint(config, "chat/completions"),
            timeoutSec = config.timeoutSec,
            headers = {
                append(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
            },
            body = requestBody,
        ).takeWhile { frame ->
            done = frame.data.trim() == "[DONE]"
            !done
        }.collect { frame ->
            if (frame.data.isBlank()) return@collect
            val chunk = json.parseToJsonElement(frame.data).jsonObject
            when (val error = chunk["error"]) {
                null, JsonNull -> Unit
                is JsonPrimitive -> if (error.content.isNotBlank()) throw ChatCompletionsStreamException(error.content)
                else -> throw ChatCompletionsStreamException(
                    (error as? JsonObject)?.string("message") ?: error.toString(),
                )
            }
            chunk["usage"]?.asObjectOrNull()?.let {
                usage = parseUsage(it, usage)
            }

            val choice = chunk["choices"]
                ?.asArrayOrNull()
                ?.firstNotNullOfOrNull { element ->
                    element.asObjectOrNull()?.takeIf { (it.int("index") ?: 0) == 0 }
                }
                ?: return@collect
            choice.string("finish_reason")?.takeIf(String::isNotBlank)?.let {
                finishReason = it
            }
            val delta = choice["delta"]?.asObjectOrNull() ?: return@collect

            delta.string("content")?.takeIf(String::isNotEmpty)?.let {
                text.append(it)
                emit(LlmEvent.TextDelta(it))
            }

            delta.string("refusal")?.takeIf(String::isNotEmpty)?.let {
                refusal.append(it)
                emit(LlmEvent.TextDelta(it))
            }

            val reasoningDelta = delta.string("reasoning_content")?.takeIf(String::isNotEmpty)
                ?: delta.string("reasoning")?.takeIf(String::isNotEmpty)
                ?: delta.string("reasoning_text")?.takeIf(String::isNotEmpty)
            if (reasoningDelta != null) {
                reasoning.append(reasoningDelta)
                emit(LlmEvent.ReasoningDelta(reasoningDelta))
            }
            delta.string("reasoning_opaque")?.takeIf(String::isNotEmpty)?.let { reasoningOpaque = it }

            delta["tool_calls"]?.asArrayOrNull()?.forEach { element ->
                val toolCall = element.asObjectOrNull() ?: return@forEach
                val index = toolCall.int("index") ?: 0
                val function = toolCall["function"]?.asObjectOrNull()
                val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                val callId = toolCall.string("id")?.takeIf(String::isNotBlank)
                val name = function?.string("name")?.takeIf { it.isNotBlank() && !it.contentEquals(accumulator.name) }
                val argumentsDelta = function?.string("arguments").orEmpty()
                callId?.let { accumulator.callId = it }
                name?.let(accumulator.name::append)
                accumulator.arguments.append(argumentsDelta)
                emit(
                    LlmEvent.ToolCallDelta(
                        index = index,
                        callId = callId,
                        name = name,
                        argumentsDelta = argumentsDelta,
                    ),
                )
            }
        }

        if (!done && finishReason == null) {
            throw ChatCompletionsStreamException("Chat Completions stream ended without [DONE] or finish_reason")
        }
        if (toolCalls.isNotEmpty() && (finishReason == "length" || finishReason == "content_filter")) {
            throw ChatCompletionsStreamException("Chat Completions tool calls interrupted by finish_reason=$finishReason")
        }

        val content = buildList {
            if (reasoning.isNotEmpty() || reasoningOpaque != null) {
                add(
                    LlmOutputContent.Reasoning(
                        sourceFormat = format,
                        text = reasoning.toString(),
                        opaque = reasoningOpaque?.let { value ->
                            buildJsonObject { put("reasoning_opaque", value) }
                        },
                    ),
                )
            }
            if (text.isNotEmpty()) {
                add(LlmOutputContent.Text(text.toString()))
            }
            if (refusal.isNotEmpty()) {
                add(LlmOutputContent.Refusal(refusal.toString()))
            }
            toolCalls.toSortedMap().values.forEach { toolCall ->
                add(
                    LlmOutputContent.ToolCall(
                        callId = toolCall.callId,
                        name = toolCall.name.toString(),
                        arguments = json.parseArguments(toolCall.arguments.toString().ifBlank { "{}" }),
                    ),
                )
            }
        }
        emit(
            LlmEvent.Completed(
                LlmResult(
                    content = content,
                    usage = usage,
                    finishReason = finishReason,
                ),
            ),
        )
    }

    private fun buildRequest(
        model: ModelConfig,
        call: LlmCall,
    ): JsonObject = buildRequestBody(model.extraBody) {
        put("model", model.model)
        put(
            "messages",
            messagesToJson(call),
        )
        if (call.tools.isNotEmpty()) {
            put("tools", toolsAsChatJson(call.tools))
        }
        when (model.toolChoice) {
            ToolChoice.FORCE -> put("tool_choice", "required")
            ToolChoice.NONE -> put("tool_choice", "none")
            else -> Unit
        }
        put("stream", true)
        put(
            "stream_options",
            buildJsonObject {
                put("include_usage", true)
            },
        )
    }

    private fun messagesToJson(
        call: LlmCall,
    ): JsonArray = buildJsonArray {
        call.system?.let {
            add(
                buildJsonObject {
                    put("role", "system")
                    put("content", it)
                },
            )
        }

        val pendingImageMessages = mutableListOf<JsonObject>()
        fun flushPendingImages() {
            pendingImageMessages.forEach(::add)
            pendingImageMessages.clear()
        }

        call.messages.forEach { message ->
            if (message !is LlmMessage.ToolResult) {
                flushPendingImages()
                add(messageToJson(message))
                return@forEach
            }

            val textParts = message.content.filterIsInstance<LlmInputContent.Text>()
            val imageParts = message.content.filterIsInstance<LlmInputContent.Image>()
            val text = textParts.joinToString("\n") { it.text }
            add(
                buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", message.callId)
                    put(
                        "content",
                        text.ifEmpty {
                            if (imageParts.isEmpty()) {
                                ""
                            } else {
                                "[Refer to the image below for tool result ${message.callId}]"
                            }
                        },
                    )
                },
            )
            if (imageParts.isNotEmpty()) {
                pendingImageMessages += buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put(
                                        "text",
                                        "(Images from tool result ${message.callId}:)",
                                    )
                                },
                            )
                            imageParts.forEach { add(imageToChatJson(it)) }
                        },
                    )
                }
            }
        }
        flushPendingImages()
    }

    private fun messageToJson(message: LlmMessage): JsonObject = when (message) {
        is LlmMessage.Developer -> buildJsonObject {
            put("role", if (config.useDeveloperRole) "developer" else "user")
            put("content", message.content)
        }

        is LlmMessage.User -> buildJsonObject {
            put("role", "user")
            put("content", inputContentToChatJson(message.content))
        }

        is LlmMessage.Assistant -> buildJsonObject {
            put("role", "assistant")
            put("content", message.content.filterIsInstance<LlmOutputContent.Text>().joinToString("") { it.text })
            val refusal = message.content.filterIsInstance<LlmOutputContent.Refusal>().joinToString("") { it.refusal }
            if (refusal.isNotEmpty()) put("refusal", refusal)

            val reasoning = message.content
                .filterIsInstance<LlmOutputContent.Reasoning>()
            val reasoningText = reasoning.joinToString("") { it.text }
            if (reasoningText.isNotEmpty()) {
                put("reasoning_content", reasoningText)
            }
            reasoning
                .firstNotNullOfOrNull(LlmOutputContent.Reasoning::opaqueSignature)
                ?.let { put("reasoning_opaque", it) }

            val toolCalls = message.content.filterIsInstance<LlmOutputContent.ToolCall>()
            if (toolCalls.isNotEmpty()) {
                put(
                    "tool_calls",
                    buildJsonArray {
                        toolCalls.forEach { toolCall ->
                            add(
                                buildJsonObject {
                                    put("id", toolCall.callId)
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", toolCall.name)
                                            put("arguments", toolCall.arguments.toString())
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }

        is LlmMessage.ToolResult -> error(
            "Tool results are encoded by messagesToJson",
        )
    }

    private fun inputContentToChatJson(content: List<LlmInputContent>): JsonElement {
        if (content.size == 1 && content.single() is LlmInputContent.Text) {
            return JsonPrimitive((content.single() as LlmInputContent.Text).text)
        }

        return buildJsonArray {
            content.forEach {
                add(
                    when (it) {
                        is LlmInputContent.Text -> buildJsonObject {
                            put("type", "text")
                            put("text", it.text)
                        }

                        is LlmInputContent.Image -> imageToChatJson(it)
                    },
                )
            }
        }
    }

    private fun imageToChatJson(
        image: LlmInputContent.Image,
    ): JsonObject = buildJsonObject {
        put("type", "image_url")
        put(
            "image_url",
            buildJsonObject {
                put("url", image.url)
                image.detail?.let { detail ->
                    put(
                        "detail",
                        when (detail) {
                            ImageDetail.LOW -> "low"
                            ImageDetail.HIGH -> "high"
                        },
                    )
                }
            },
        )
    }

    private fun parseUsage(
        value: JsonObject,
        previous: LlmUsage,
    ): LlmUsage {
        val details = value["prompt_tokens_details"]?.asObjectOrNull()
        return LlmUsage(
            inputTokens = value.long("prompt_tokens") ?: previous.inputTokens,
            outputTokens = value.long("completion_tokens") ?: previous.outputTokens,
            // prompt_cache_miss_tokens 是未命中缓存的输入，不代表缓存写入，不记为 cacheCreation。
            cacheCreationTokens = previous.cacheCreationTokens,
            cacheReadTokens = value.long("prompt_cache_hit_tokens")
                ?: details?.long("cached_tokens")
                ?: previous.cacheReadTokens,
        )
    }

    private class ToolCallAccumulator {
        var callId: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }
}

class ChatCompletionsStreamException(
    message: String,
) : RuntimeException(message)

private fun JsonElement.asObjectOrNull(): JsonObject? =
    this as? JsonObject

private fun JsonElement.asArrayOrNull(): JsonArray? =
    this as? JsonArray

private fun JsonObject.string(key: String): String? =
    get(key)
        ?.takeUnless { it is JsonNull }
        ?.jsonPrimitive
        ?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    get(key)?.jsonPrimitive?.intOrNull

private fun JsonObject.long(key: String): Long? =
    get(key)?.jsonPrimitive?.longOrNull
