package ink.chyk.edelweiss.llm.messages

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.*
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

class AnthropicMessagesApi(
    model: ModelConfig,
    transport: SseHttpTransport,
    json: Json,
    requestLog: ModelRequestLog? = null,
) : LlmApi(model, transport, json, requestLog) {
    override fun stream(
        call: LlmCall,
    ): Flow<LlmEvent> = flow {
        val blocks = mutableMapOf<Int, BlockAccumulator>()
        var usage = LlmUsage()
        var stopReason: String? = null
        var messageStarted = false
        var messageStopped = false

        transport.post(
            url = endpoint(config, "messages"),
            timeoutSec = config.timeoutSec,
            headers = {
                append("x-api-key", config.apiKey)
                append("anthropic-version", "2023-06-01")
                append("anthropic-beta", "prompt-caching-2024-07-31")
            },
            body = buildRequest(config, call),
        ).collect { frame ->
            if (frame.data == "[DONE]") {
                return@collect
            }
            val event = json.parseToJsonElement(frame.data).asObjectOrNull()
                ?: return@collect
            when (event.string("type") ?: frame.event) {
                "message_start" -> {
                    messageStarted = true
                    val initialUsage = event["message"]
                        ?.asObjectOrNull()
                        ?.get("usage")
                        ?.asObjectOrNull()
                    if (initialUsage != null) {
                        usage = usage.merge(initialUsage)
                    }
                }

                "content_block_start" -> {
                    val index = event.int("index") ?: 0
                    val block = event["content_block"]?.asObjectOrNull()
                        ?: return@collect
                    val accumulator = BlockAccumulator(
                        type = block.string("type").orEmpty(),
                        callId = block.string("id"),
                        name = block.string("name"),
                        text = StringBuilder(
                            block.string("text")
                                ?: block.string("thinking")
                                ?: "",
                        ),
                        signature = StringBuilder(block.string("signature").orEmpty()),
                        initialInput = block["input"],
                        opaque = block.takeIf {
                            it.string("type") == "redacted_thinking"
                        },
                    )
                    blocks[index] = accumulator
                    if (accumulator.type == "tool_use") {
                        emit(
                            LlmEvent.ToolCallDelta(
                                index = index,
                                callId = accumulator.callId,
                                name = accumulator.name,
                            ),
                        )
                    }
                }

                "content_block_delta" -> {
                    val index = event.int("index") ?: 0
                    val delta = event["delta"]?.asObjectOrNull()
                        ?: return@collect
                    val block = blocks.getOrPut(index) {
                        BlockAccumulator(type = "")
                    }
                    when (delta.string("type")) {
                        "text_delta" -> {
                            val value = delta.string("text").orEmpty()
                            block.text.append(value)
                            emit(LlmEvent.TextDelta(value))
                        }

                        "thinking_delta" -> {
                            val value = delta.string("thinking").orEmpty()
                            block.text.append(value)
                            emit(LlmEvent.ReasoningDelta(value))
                        }

                        "signature_delta" -> {
                            block.signature.append(delta.string("signature").orEmpty())
                        }

                        "input_json_delta" -> {
                            val value = delta.string("partial_json").orEmpty()
                            block.arguments.append(value)
                            block.hasArgumentDeltas = true
                            emit(
                                LlmEvent.ToolCallDelta(
                                    index = index,
                                    argumentsDelta = value,
                                ),
                            )
                        }
                    }
                }

                "content_block_stop" -> {
                    val index = event.int("index") ?: return@collect
                    blocks[index]?.stopped = true
                }

                "message_delta" -> {
                    event["delta"]
                        ?.asObjectOrNull()
                        ?.string("stop_reason")
                        ?.let { stopReason = it }
                    event["usage"]?.asObjectOrNull()?.let {
                        usage = usage.merge(it)
                    }
                }

                "message_stop" -> messageStopped = true

                "error" -> {
                    val error = event["error"]?.asObjectOrNull()
                    throw AnthropicStreamException(
                        error?.string("type"),
                        error?.string("message") ?: "Anthropic Messages API stream failed",
                    )
                }
            }
        }

        if (!messageStarted) {
            throw AnthropicStreamException(
                type = null,
                message = "Anthropic Messages API stream ended before message_start",
            )
        }
        if (!messageStopped) {
            throw AnthropicStreamException(
                type = null,
                message = "Anthropic Messages API stream ended before message_stop",
            )
        }
        if (blocks.values.any { !it.stopped }) {
            throw AnthropicStreamException(
                type = null,
                message = "Anthropic Messages API stream ended before content_block_stop",
            )
        }
        if (stopReason == null) {
            throw AnthropicStreamException(
                type = null,
                message = "Anthropic Messages API stream ended without stop_reason",
            )
        }

        val content = blocks.toSortedMap().values.mapNotNull { block ->
            when (block.type) {
                "text" -> LlmOutputContent.Text(block.text.toString())
                "thinking" -> LlmOutputContent.Reasoning(
                    sourceFormat = format,
                    text = block.text.toString(),
                    signature = block.signature
                        .takeIf(StringBuilder::isNotEmpty)
                        ?.toString(),
                )

                "redacted_thinking" -> LlmOutputContent.Reasoning(
                    sourceFormat = format,
                    text = "",
                    opaque = block.opaque,
                )

                "tool_use" -> LlmOutputContent.ToolCall(
                    callId = block.callId.orEmpty(),
                    name = block.name.orEmpty(),
                    arguments = toolInput(block),
                )

                else -> null
            }
        }
        emit(
            LlmEvent.Completed(
                LlmResult(
                    content = content,
                    // Anthropic 的 input_tokens 不含缓存读写，统一成总输入后再交给上层。
                    usage = usage.copy(
                        inputTokens = usage.inputTokens +
                            (usage.cacheCreationTokens ?: 0L) +
                            (usage.cacheReadTokens ?: 0L),
                    ),
                    finishReason = stopReason,
                ),
            ),
        )
    }

    private fun buildRequest(
        model: ModelConfig,
        call: LlmCall,
    ): JsonObject = buildRequestBody(model.extraBody) {
        put("model", model.model)
        if (model.extraBody?.containsKey("max_tokens") != true) {
            put("max_tokens", DEFAULT_MAX_TOKENS)
        }
        call.system?.let {
            put(
                "system",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", it)
                            put("cache_control", ephemeralCacheControl())
                        },
                    )
                },
            )
        }
        put(
            "messages",
            withMessageCacheBreakpoint(messagesToJson(call.messages)),
        )
        if (call.tools.isNotEmpty()) {
            val tools = toolsAsAnthropicJson(call.tools)
            put(
                "tools",
                JsonArray(
                    tools.mapIndexed { index, tool ->
                        if (index != tools.lastIndex) {
                            tool
                        } else {
                            buildJsonObject {
                                tool.jsonObject.forEach { (key, value) ->
                                    put(key, value)
                                }
                                put("cache_control", ephemeralCacheControl())
                            }
                        }
                    },
                ),
            )
        }
        when (model.toolChoice) {
            ToolChoice.FORCE -> put(
                "tool_choice",
                buildJsonObject {
                    put("type", "any")
                },
            )

            ToolChoice.NONE -> put(
                "tool_choice",
                buildJsonObject {
                    put("type", "none")
                },
            )

            else -> Unit
        }
        put("stream", true)
    }

    private fun withMessageCacheBreakpoint(
        messages: JsonArray,
    ): JsonArray {
        if (messages.isEmpty()) {
            return messages
        }

        val mutableMessages = messages.map(JsonElement::jsonObject).toMutableList()
        val target = findCacheBreakpoint(mutableMessages) ?: return messages
        val (messageIndex, blockIndex) = target
        val message = mutableMessages[messageIndex]
        val content = message["content"] as? JsonArray ?: return messages
        val block = content[blockIndex].jsonObject

        val cachedBlock = buildJsonObject {
            block.forEach { (key, value) -> put(key, value) }
            put("cache_control", ephemeralCacheControl())
        }
        mutableMessages[messageIndex] = buildJsonObject {
            message.forEach { (key, value) -> put(key, value) }
            put(
                "content",
                JsonArray(
                    content.mapIndexed { index, element ->
                        if (index == blockIndex) cachedBlock else element
                    },
                ),
            )
        }
        return JsonArray(mutableMessages)
    }

    private fun findCacheBreakpoint(
        messages: List<JsonObject>,
    ): Pair<Int, Int>? {
        for (messageIndex in messages.indices.reversed()) {
            val message = messages[messageIndex]
            val content = message["content"] as? JsonArray ?: continue
            val candidates = if (messageIndex == messages.lastIndex) {
                content.indices.reversed().filter { blockIndex ->
                    content[blockIndex].jsonObject.string("type") == "tool_result"
                }
            } else {
                content.indices.reversed()
            }
            for (blockIndex in candidates) {
                val block = content[blockIndex].jsonObject
                if (!block.isCacheableContentBlock()) {
                    continue
                }
                return messageIndex to blockIndex
            }
        }
        return null
    }

    private fun JsonObject.isCacheableContentBlock(): Boolean =
        when (val type = string("type")) {
            in NON_CACHEABLE_BLOCK_TYPES -> false
            "text" -> !string("text").isNullOrEmpty()
            null -> false
            else -> type.isNotEmpty()
        }

    private fun ephemeralCacheControl(): JsonObject = buildJsonObject {
        put("type", "ephemeral")
    }

    private fun toolInput(block: BlockAccumulator): JsonObject {
        val input = if (block.hasArgumentDeltas) {
            json.parseArguments(block.arguments.toString())
        } else {
            block.initialInput ?: JsonObject(emptyMap())
        }
        return input as? JsonObject ?: throw AnthropicStreamException(
            type = null,
            message = "Anthropic Messages API returned a non-object tool_use input",
        )
    }

    private fun messagesToJson(
        messages: List<LlmMessage>,
    ): JsonArray {
        val idRemap = buildToolIdRemap(messages)
        val merged = mutableListOf<JsonObject>()
        messages.forEach { message ->
            val encoded = messageToJson(message, idRemap)
            val previous = merged.lastOrNull()
            if (
                previous == null ||
                previous.string("role") != encoded.string("role")
            ) {
                merged += encoded
                return@forEach
            }

            val previousContent = previous["content"] as? JsonArray
                ?: JsonArray(emptyList())
            val nextContent = encoded["content"] as? JsonArray
                ?: JsonArray(emptyList())
            merged[merged.lastIndex] = buildJsonObject {
                previous.forEach { (key, value) -> put(key, value) }
                put(
                    "content",
                    buildJsonArray {
                        previousContent.forEach(::add)
                        nextContent.forEach(::add)
                    },
                )
            }
        }
        return JsonArray(merged)
    }

    private fun buildToolIdRemap(
        messages: List<LlmMessage>,
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val used = mutableSetOf<String>()

        fun assign(id: String) {
            if (id in result) {
                return
            }
            val base = id.replace(INVALID_TOOL_ID_CHARACTER, "_")
                .ifEmpty { "id" }
            var candidate = base
            var suffix = 2
            while (!used.add(candidate)) {
                candidate = "${base}_${suffix++}"
            }
            result[id] = candidate
        }

        messages.forEach { message ->
            when (message) {
                is LlmMessage.Assistant -> message.content
                    .filterIsInstance<LlmOutputContent.ToolCall>()
                    .forEach { assign(it.callId) }

                is LlmMessage.ToolResult -> assign(message.callId)
                is LlmMessage.User, is LlmMessage.Developer -> Unit
            }
        }
        return result
    }

    private fun messageToJson(
        message: LlmMessage,
        idRemap: Map<String, String>,
    ): JsonObject = when (message) {
        is LlmMessage.Developer -> messageToJson(
            LlmMessage.User(listOf(LlmInputContent.Text(message.content))), idRemap,
        )

        is LlmMessage.User -> buildJsonObject {
            put("role", "user")
            put(
                "content",
                buildJsonArray {
                    message.content.forEach { add(inputContentToAnthropicJson(it)) }
                },
            )
        }

        is LlmMessage.Assistant -> buildJsonObject {
            put("role", "assistant")
            put(
                "content",
                buildJsonArray {
                    message.content.forEach { content ->
                        add(
                            when (content) {
                                is LlmOutputContent.Text -> buildJsonObject {
                                    put("type", "text")
                                    put("text", content.text)
                                }

                                is LlmOutputContent.Refusal -> buildJsonObject {
                                    put("type", "text")
                                    put("text", content.refusal)
                                }

                                is LlmOutputContent.Reasoning ->
                                    if (
                                        content.sourceFormat == ModelApiFormat.ANTHROPIC_MESSAGES &&
                                        content.opaque != null
                                    ) {
                                        content.opaque
                                    } else {
                                        buildJsonObject {
                                            put("type", "thinking")
                                            put("thinking", content.text)
                                            content.opaqueSignature()?.let {
                                                put("signature", it)
                                            }
                                        }
                                    }

                                is LlmOutputContent.ToolCall -> buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", idRemap[content.callId] ?: content.callId)
                                    put("name", content.name)
                                    put(
                                        "input",
                                        content.arguments as? JsonObject
                                            ?: JsonObject(emptyMap()),
                                    )
                                }
                            },
                        )
                    }
                },
            )
        }

        is LlmMessage.ToolResult -> buildJsonObject {
            put("role", "user")
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "tool_result")
                            put(
                                "tool_use_id",
                                idRemap[message.callId] ?: message.callId,
                            )
                            put(
                                "content",
                                buildJsonArray {
                                    message.content.forEach {
                                        add(inputContentToAnthropicJson(it))
                                    }
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    private fun inputContentToAnthropicJson(
        content: LlmInputContent,
    ): JsonObject = when (content) {
        is LlmInputContent.Text -> buildJsonObject {
            put("type", "text")
            put("text", content.text)
        }

        is LlmInputContent.Image -> buildJsonObject {
            put("type", "image")
            put("source", imageSource(content.url))
        }
    }

    private fun imageSource(url: String): JsonObject {
        val match = DATA_URL.matchEntire(url)
        if (match != null) {
            return buildJsonObject {
                put("type", "base64")
                put("media_type", match.groupValues[1])
                put("data", match.groupValues[2])
            }
        }

        return buildJsonObject {
            put("type", "url")
            put("url", url)
        }
    }

    private fun LlmUsage.merge(value: JsonObject): LlmUsage = copy(
        inputTokens = value.long("input_tokens") ?: inputTokens,
        outputTokens = value.long("output_tokens") ?: outputTokens,
        cacheCreationTokens = value.long("cache_creation_input_tokens")
            ?: cacheCreationTokens,
        cacheReadTokens = value.long("cache_read_input_tokens")
            ?: cacheReadTokens,
    )

    private data class BlockAccumulator(
        val type: String,
        val callId: String? = null,
        val name: String? = null,
        val text: StringBuilder = StringBuilder(),
        val signature: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
        val initialInput: JsonElement? = null,
        var hasArgumentDeltas: Boolean = false,
        val opaque: JsonObject? = null,
        var stopped: Boolean = false,
    )

    private companion object {
        const val DEFAULT_MAX_TOKENS = 8192
        val DATA_URL = Regex("^data:([^;,]+);base64,(.+)$")
        val INVALID_TOOL_ID_CHARACTER = Regex("[^a-zA-Z0-9_-]")
        val NON_CACHEABLE_BLOCK_TYPES = setOf(
            "thinking",
            "redacted_thinking",
        )
    }
}

class AnthropicStreamException(
    type: String?,
    message: String,
) : RuntimeException(
    if (type == null) message else "$type: $message",
)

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
