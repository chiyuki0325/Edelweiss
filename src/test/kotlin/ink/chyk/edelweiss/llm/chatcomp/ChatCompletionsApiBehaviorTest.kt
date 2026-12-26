package ink.chyk.edelweiss.llm.chatcomp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Chat Completions 的标准协议与兼容字段测试。
 *
 * 依据固定提交上的 OpenAI OpenAPI：
 * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml
 * 标准协议测试覆盖消息、工具调用、流式 chunk 与 usage 字段。
 *
 * reasoning 在 Chat Completions 中没有标准字段；不同兼容实现使用
 * `reasoning_content`、`reasoning_text` 或 `reasoning` 等私有字段。
 */
class ChatCompletionsApiBehaviorTest {
    private val json = Json

    /**
     * 文档：OpenAPI → ChatCompletionTool / ChatCompletionToolChoiceOption。
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L47369-L47413
     * 行为：tools 必须是 function tool 的标准形状；强制调用映射为 tool_choice="required"。
     */
    @Test
    fun `function tools and forced tool choice use the standard shape`() = withChatApi(
        response = completeText("ok"),
        toolChoice = ToolChoice.FORCE,
    ) { api, requestBodies ->
        val parameters = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("location", buildJsonObject { put("type", "string") })
                },
            )
        }
        api.execute(
            LlmCall(
                messages = listOf(user("weather?")),
                tools = listOf(
                    LlmTool(
                        name = "get_weather",
                        description = "Get current weather.",
                        parameters = parameters,
                    ),
                ),
            ),
        ).toList()

        val body = requestBodies.single()
        val tool = body["tools"]!!.jsonArray.single().jsonObject
        val function = tool["function"]!!.jsonObject

        assertEquals("function", tool["type"]?.jsonPrimitive?.content)
        assertEquals("get_weather", function["name"]?.jsonPrimitive?.content)
        assertEquals("Get current weather.", function["description"]?.jsonPrimitive?.content)
        assertEquals(parameters, function["parameters"])
        assertEquals("required", body["tool_choice"]?.jsonPrimitive?.content)
    }

    /**
     * 文档：OpenAPI → ChatCompletionMessageToolCallChunk / ChatCompletionStreamResponseDelta。
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L46477-L46503
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L47292-L47295
     * 文档：OpenAPI → ChatCompletionRequestAssistantMessage / ChatCompletionRequestToolMessage。
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L46696-L46697
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L46972-L46999
     * 文档：OpenAPI → ChatCompletionStreamResponseChoice.finish_reason。
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L49111-L49137
     * 行为：交错到达的并行 tool_calls delta 必须按 index 聚合；回放时保留
     * assistant.tool_calls 的顺序，并用 role="tool" + tool_call_id 回应每个调用。
     */
    @Test
    fun `parallel tool call deltas aggregate and replay with tool messages`() = withChatApi(
        response = chatSse(
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_01","type":"function","function":{"name":"get_weather","arguments":""}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_02","type":"function","function":{"name":"get_time","arguments":""}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"location\":"}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"{\"timezone\":"}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Shanghai\"}"}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\"Asia/Shanghai\"}"}}]},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        ),
    ) { api, requestBodies ->
        val tools = listOf(
            LlmTool(
                name = "get_weather",
                parameters = buildJsonObject { put("type", "object") },
            ),
            LlmTool(
                name = "get_time",
                parameters = buildJsonObject { put("type", "object") },
            ),
        )
        val first = api.execute(
            LlmCall(
                messages = listOf(user("weather and time?")),
                tools = tools,
            ),
        ).toList().completed()
        val calls = first.content.filterIsInstance<LlmOutputContent.ToolCall>()

        assertEquals("tool_calls", first.finishReason)
        assertEquals(listOf("get_weather", "get_time"), calls.map { it.name })
        assertEquals(listOf("call_01", "call_02"), calls.map { it.callId })
        assertEquals(
            "Shanghai",
            calls[0].arguments.jsonObject["location"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "Asia/Shanghai",
            calls[1].arguments.jsonObject["timezone"]?.jsonPrimitive?.content,
        )

        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather and time?"),
                    LlmMessage.Assistant(first.content),
                    LlmMessage.ToolResult(
                        callId = calls[0].callId,
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                    LlmMessage.ToolResult(
                        callId = calls[1].callId,
                        content = listOf(LlmInputContent.Text("09:00")),
                    ),
                ),
                tools = tools,
            ),
        ).toList()

        val messages = requestBodies.last().messages()
        val assistant = messages.single { it.role() == "assistant" }
        val replayedCalls = assistant["tool_calls"]!!.jsonArray.map { it.jsonObject }
        val toolMessages = messages.filter { it.role() == "tool" }

        assertEquals(listOf("call_01", "call_02"), replayedCalls.map { it["id"]?.jsonPrimitive?.content })
        assertEquals(
            listOf("get_weather", "get_time"),
            replayedCalls.map {
                it["function"]?.jsonObject?.get("name")?.jsonPrimitive?.content
            },
        )
        assertEquals(
            listOf("call_01", "call_02"),
            toolMessages.map { it["tool_call_id"]?.jsonPrimitive?.content },
        )
        assertEquals(
            listOf("sunny", "09:00"),
            toolMessages.map { it["content"]?.jsonPrimitive?.content },
        )
    }

    /**
     * 文档：OpenAPI → ChatCompletionStreamOptions / ChatCompletionStreamResponse / usage。
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L47186-L47208
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L49073-L49079
     * https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml#L49175-L49188
     * 行为：请求显式开启 include_usage；最后一个 choices=[] 的 usage chunk
     * 仍必须被解析，不能因为没有 choice 就提前丢弃。
     */
    @Test
    fun `usage only chunk with empty choices is parsed`() = withChatApi(
        response = chatSse(
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":null}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13,"prompt_tokens_details":{"cached_tokens":4}}}""",
        ),
    ) { api, requestBodies ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()
        val body = requestBodies.single()

        assertEquals(true, body["stream"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            "true",
            body["stream_options"]?.jsonObject?.get("include_usage")?.jsonPrimitive?.content,
        )
        assertEquals(LlmOutputContent.Text("ok"), result.content.single())
        assertEquals(10L, result.usage.inputTokens)
        assertEquals(3L, result.usage.outputTokens)
        assertEquals(4L, result.usage.cacheReadTokens)
    }

    @Test
    fun `reasoning aliases share one delta and replay uses the last opaque value`() = withChatApi(
        response = chatSse(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"ha","reasoning":"ha"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_content":"ha","reasoning":"ignored","reasoning_text":"ignored"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_content":"","reasoning":"!"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_content":null,"reasoning":"!","reasoning_text":"ignored"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning":"!"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_text":"!"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_opaque":"first"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_opaque":"last"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        ),
    ) { api, requestBodies ->
        val events = api.execute(LlmCall(listOf(user("hi")))).toList()
        assertEquals(listOf("ha", "ha", "!", "!", "!", "!"), events.filterIsInstance<LlmEvent.ReasoningDelta>().map { it.text })
        val content = events.completed().content
        val reasoning = content.single() as LlmOutputContent.Reasoning
        assertEquals("haha!!!!", reasoning.text)
        assertEquals("last", reasoning.opaque?.get("reasoning_opaque")?.jsonPrimitive?.content)

        api.execute(LlmCall(listOf(user("hi"), LlmMessage.Assistant(content), user("next")))).toList()
        val replay = requestBodies.last().messages().single { it.role() == "assistant" }
        assertEquals("haha!!!!", replay["reasoning_content"]?.jsonPrimitive?.content)
        assertEquals("last", replay["reasoning_opaque"]?.jsonPrimitive?.content)
    }

    /**
     * 兼容行为：部分实现（如 MiniMax M4）在流式 tool_calls 的后续分片里
     * 继续给出 `"id":""`，不能用它覆盖首个分片里已经拿到的有效 id。
     * 并行调用中未提供 id 的分片也要保留各自的 id，并让回放时的
     * tool_call_id 仍能对应上。
     */
    @Test
    fun `blank tool call id in later deltas keeps the first valid id`() = withChatApi(
        response = chatSse(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_01","type":"function","function":{"name":"get_weather","arguments":""}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_02","type":"function","function":{"name":"get_time","arguments":""}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"get_weather","arguments":"{\"location\":\"Shanghai\"}"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"","function":{"arguments":""}}]}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"","function":{"arguments":"{\"timezone\":\"Asia/Shanghai\"}"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        ),
    ) { api, requestBodies ->
        val tools = listOf(
            LlmTool(name = "get_weather", parameters = buildJsonObject { put("type", "object") }),
            LlmTool(name = "get_time", parameters = buildJsonObject { put("type", "object") }),
        )
        val result = api.execute(
            LlmCall(messages = listOf(user("weather and time?")), tools = tools),
        ).toList().completed()
        val calls = result.content.filterIsInstance<LlmOutputContent.ToolCall>()

        assertEquals(listOf("get_weather", "get_time"), calls.map { it.name })
        assertEquals(listOf("call_01", "call_02"), calls.map { it.callId })
        assertEquals("Shanghai", calls[0].arguments.jsonObject["location"]?.jsonPrimitive?.content)
        assertEquals("Asia/Shanghai", calls[1].arguments.jsonObject["timezone"]?.jsonPrimitive?.content)

        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather and time?"),
                    LlmMessage.Assistant(result.content),
                    LlmMessage.ToolResult(
                        callId = calls[0].callId,
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                    LlmMessage.ToolResult(
                        callId = calls[1].callId,
                        content = listOf(LlmInputContent.Text("09:00")),
                    ),
                ),
                tools = tools,
            ),
        ).toList()

        val messages = requestBodies.last().messages()
        val replayedCalls = messages.single { it.role() == "assistant" }["tool_calls"]!!
            .jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("call_01", "call_02"),
            replayedCalls.map { it["id"]?.jsonPrimitive?.content },
        )
        assertEquals(
            listOf("call_01", "call_02"),
            messages.filter { it.role() == "tool" }.map { it["tool_call_id"]?.jsonPrimitive?.content },
        )
    }

    @Test
    fun `interrupted streams cannot complete tool calls even with valid arguments`() {
        val tool = """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"x","function":{"name":"ping","arguments":"{}"}}]}}]}"""
        val unfinished = """{"choices":[{"index":0,"delta":{},"finish_reason":""}]}"""
        val truncated = """{"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}"""
        for (response in listOf("data: $tool\n\ndata: $unfinished\n\n", chatSse(tool, truncated))) {
            withChatApi(response) { api, _ ->
                assertFailsWith<ChatCompletionsStreamException> {
                    api.execute(LlmCall(listOf(user("ping")))).toList()
                }
            }
        }
    }

    @Test
    fun `done ends the response before any trailing frames`() = withChatApi(
        response = "\uFEFFdata: " + """{"error":null,"choices":[{"index":0,"delta":{"content":"ok"}}]}""" +
            "\n\ndata:\n\ndata:  [DONE]  \n\ndata: {\"error\":\"late\"}\n\n",
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()
        assertEquals(listOf(LlmOutputContent.Text("ok")), result.content)
    }

    @Test
    fun `refusal survives replay and a terminal choice permits EOF without done`() = withChatApi(
        response = chatSse(
            """{"choices":[{"index":0,"delta":{"refusal":"cannot "}}]}""",
            """{"choices":[{"index":0,"delta":{"refusal":"answer"},"finish_reason":"stop"}]}""",
            """{"error":"","choices":[{"index":0,"delta":{},"finish_reason":""}]}""",
        ).removeSuffix("data: [DONE]\n\n"),
    ) { api, bodies ->
        val events = api.execute(LlmCall(listOf(user("hi")))).toList()
        assertEquals(listOf("cannot ", "answer"), events.filterIsInstance<LlmEvent.TextDelta>().map { it.text })
        val result = events.completed()
        assertEquals("stop", result.finishReason)
        assertEquals(listOf(LlmOutputContent.Refusal("cannot answer")), result.content)
        api.execute(LlmCall(listOf(user("hi"), LlmMessage.Assistant(result.content), user("next")))).toList()
        val replay = bodies.last().messages().single { it.role() == "assistant" }
        assertEquals("cannot answer", replay["refusal"]?.jsonPrimitive?.content)
        assertEquals("", replay["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `developer instructions respect the model setting without changing user roles`() {
        for ((override, expected) in listOf(null to "user", true to "developer")) {
            withChatApi(completeText("ok"), override) { api, bodies ->
                api.execute(LlmCall(listOf(user("question"), LlmMessage.Developer("instruction")))).toList()
                val messages = bodies.single().getValue("messages").jsonArray
                assertEquals(listOf("user", expected), messages.map { it.jsonObject.getValue("role").jsonPrimitive.content })
            }
        }
    }

    private fun withChatApi(
        response: String,
        developerRole: Boolean? = null,
        toolChoice: ToolChoice? = null,
        block: suspend (ChatCompletionsApi, List<JsonObject>) -> Unit,
    ) {
        val requestBodies = mutableListOf<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "chat-completions-test-server").apply { isDaemon = true }
        }
        server.createContext("/v1/chat/completions") { exchange ->
            requestBodies += json.parseToJsonElement(
                exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8),
            ).jsonObject
            exchange.respondSse(response)
        }
        server.start()

        val client = HttpClient(Java)
        try {
            val api = ChatCompletionsApi(
                model = ModelConfig(
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    apiFormat = ModelApiFormat.CHAT_COMPLETIONS,
                ).let { if (developerRole == null) it else it.copy(useDeveloperRole = developerRole) }
                    .copy(toolChoice = toolChoice),
                transport = SseHttpTransport(client),
                json = json,
            )
            runBlocking {
                block(api, requestBodies)
            }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun completeText(text: String): String = chatSse(
        """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{"content":"$text"},"finish_reason":null}]}""",
        """{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
    )

    private fun user(text: String) =
        LlmMessage.User(listOf(LlmInputContent.Text(text)))

    private fun List<LlmEvent>.completed() =
        filterIsInstance<LlmEvent.Completed>().single().result

    private fun JsonObject.messages() =
        this["messages"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.role() =
        this["role"]?.jsonPrimitive?.content

    private fun chatSse(vararg chunks: String): String = buildString {
        chunks.forEach { chunk ->
            append("data: $chunk\n\n")
        }
        append("data: [DONE]\n\n")
    }

    private fun HttpExchange.respondSse(body: String) {
        responseHeaders.add("Content-Type", "text/event-stream")
        sendResponseHeaders(200, 0)
        responseBody.use {
            it.write(body.toByteArray(StandardCharsets.UTF_8))
        }
    }
}
