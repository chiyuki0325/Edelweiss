package ink.chyk.edelweiss.llm.responses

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
        val output = sortedMapOf<Int, JsonObject>()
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
                        emit(
                            LlmEvent.ToolCallDelta(
                                index = index,
                                callId = item.string("call_id").orEmpty(),
                                name = item.string("name").orEmpty(),
                            ),
                        )
                    }
                }

                "response.output_text.delta" -> {
                    val delta = event.string("delta").orEmpty()
                    emit(LlmEvent.TextDelta(delta))
                }

                "response.reasoning_summary_text.delta",
                "response.reasoning_text.delta",
                "response.reasoning.delta",
                -> {
                    val delta = event.string("delta").orEmpty()
                    emit(LlmEvent.ReasoningDelta(delta))
                }

                "response.refusal.delta" -> {
                    val delta = event.string("delta").orEmpty()
                    emit(LlmEvent.TextDelta(delta))
                }

                "response.function_call_arguments.delta" -> {
                    val index = event.int("output_index") ?: 0
                    val delta = event.string("delta").orEmpty()
                    emit(
                        LlmEvent.ToolCallDelta(
                            index = index,
                            argumentsDelta = delta,
                        ),
                    )
                }

                "response.output_item.done" -> {
                    val index = event.int("output_index")
                        ?: throw ResponsesStreamException("Missing output_index in output_item.done")
                    output[index] = event["item"] as? JsonObject
                        ?: throw ResponsesStreamException("Missing item in output_item.done")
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

        val items = finalOutput?.map { it.jsonObject } ?: output.values.toList()
        if (finalOutput == null && items.isEmpty()) {
            throw ResponsesStreamException("No output or completed items in Responses stream")
        }
        emit(
            LlmEvent.Completed(
                LlmResult(
                    output = items,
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
        put("input", if (model.useDeveloperRole) call.input else userInstructions(call.input))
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

    private fun userInstructions(input: JsonArray): JsonArray = buildJsonArray {
        for (element in input) {
            val item = element as? JsonObject ?: json.parseToJsonElement(element.jsonPrimitive.content).jsonObject
            if (item.string("role") == "developer") {
                add(JsonObject(item + ("role" to JsonPrimitive("user"))))
            } else {
                add(element)
            }
        }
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
