package ink.chyk.edelweiss.llm.messages

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Anthropic Messages API 的关键行为契约。
 *
 * 预期只来自 Anthropic 官方文档的原始 Markdown（`platform.claude.com` 上的 `.md` 文档），
 * 不把当前实现当成规格。每条测试上方分别记录对应的文档章节与原文行号。
 */
class AnthropicMessagesApiBehaviorTest {
    private val json = Json

    /**
     * 文档：Create a Message → Body parameters → messages。
     * https://platform.claude.com/docs/en/api/messages/create.md#L48-L54
     * 行为：连续的 user turn 在请求中合并成一个 turn，并保持内容顺序。
     */
    @Test
    fun `consecutive user turns are combined into one request turn`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("first"),
                    user("second"),
                ),
            ),
        ).toList()

        val messages = requestBodies.single().messages()
        assertEquals(1, messages.size)
        assertEquals(
            listOf("first", "second"),
            messages.single().content().map { it.text() },
        )
    }

    /**
     * 文档：Create a Message → Body parameters → messages（assistant prefill）。
     * https://platform.claude.com/docs/en/api/messages/create.md#L56-L80
     * 行为：若最后一条输入是 assistant，必须原样保留为最后一条 assistant turn。
     */
    @Test
    fun `assistant prefill remains the final request turn`() = withMessagesApi(
        response = completeText("B)"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("What's the Greek name for Sun?"),
                    assistant("The best answer is ("),
                ),
            ),
        ).toList()

        val messages = requestBodies.single().messages()
        assertEquals("assistant", messages.last().role())
        assertEquals("The best answer is (", messages.last().content().single().text())
    }

    /**
     * 文档：Handle tool calls → Handling results from client tools。
     * https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls.md#L44-L58
     * 行为：tool_result.tool_use_id 必须对应上一轮 tool_use.id；后续请求继续携带同一组 tools。
     */
    @Test
    fun `tool use and result keep the same id and tool definitions`() = withMessagesApi(
        response = toolUseResponse(
            id = "toolu_01A09q90qw90lq917835lq9",
            name = "get_weather",
            fragments = listOf("{\"location\":", "\"Shanghai\"}"),
        ),
    ) { api, requestBodies ->
        val tool = LlmTool(
            name = "get_weather",
            parameters = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("location", buildJsonObject { put("type", "string") })
                    },
                )
            },
        )
        val first = api.execute(
            LlmCall(
                messages = listOf(user("weather?")),
                tools = listOf(tool),
            ),
        ).toList().completed()
        val call = first.content.single() as LlmOutputContent.ToolCall
        assertEquals("tool_use", first.finishReason)

        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(first.content),
                    LlmMessage.ToolResult(
                        callId = call.callId,
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                ),
                tools = listOf(tool),
            ),
        ).toList()

        val body = requestBodies.last()
        val messages = body.messages()
        val replayedCall = messages[1].content()
            .single { it["type"]?.jsonPrimitive?.content == "tool_use" }
        val toolResult = messages[2].content()
            .single { it["type"]?.jsonPrimitive?.content == "tool_result" }

        assertEquals(call.callId, replayedCall["id"]?.jsonPrimitive?.content)
        assertEquals(call.callId, toolResult["tool_use_id"]?.jsonPrimitive?.content)
        assertEquals(1, body["tools"]!!.jsonArray.size)
    }

    /**
     * 文档：Handle tool calls → Important formatting requirements。
     * https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls.md#L77-L81
     * https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls.md#L169-L179
     * 行为：同一 user turn 中，tool_result 必须排在后续 text 之前。
     */
    @Test
    fun `tool results precede text when the following user turn is merged`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.ToolCall(
                                callId = "toolu_01",
                                name = "get_weather",
                                arguments = buildJsonObject { put("location", "Shanghai") },
                            ),
                        ),
                    ),
                    LlmMessage.ToolResult(
                        callId = "toolu_01",
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                    user("What should I wear?"),
                ),
            ),
        ).toList()

        val finalUserTurn = requestBodies.single().messages().last()
        assertEquals("user", finalUserTurn.role())
        assertEquals(
            listOf("tool_result", "text"),
            finalUserTurn.content().map { it["type"]?.jsonPrimitive?.content },
        )
    }

    /**
     * 文档：Thinking → Preserving thinking blocks。
     * https://platform.claude.com/docs/en/build-with-claude/thinking.md#L971-L986
     * https://platform.claude.com/docs/en/build-with-claude/thinking.md#L1209-L1237
     * 行为：thinking 与 redacted_thinking 必须按原顺序、原字段值回放，不能只留下可读文本。
     */
    @Test
    fun `thinking and redacted thinking replay unchanged in original order`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reason"}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"opaque-signature"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |content_block_start
            |{"type":"content_block_start","index":1,"content_block":{"type":"redacted_thinking","data":"opaque-redacted"}}
            |content_block_stop
            |{"type":"content_block_stop","index":1}
            |content_block_start
            |{"type":"content_block_start","index":2,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":2,"delta":{"type":"text_delta","text":"answer"}}
            |content_block_stop
            |{"type":"content_block_stop","index":2}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val first = api.execute(LlmCall(listOf(user("think")))).toList().completed()

        api.execute(
            LlmCall(
                messages = listOf(
                    user("think"),
                    LlmMessage.Assistant(first.content),
                    user("continue"),
                ),
            ),
        ).toList()

        val replayed = requestBodies.last().messages()
            .single { it.role() == "assistant" }
            .content()
        assertEquals(
            listOf("thinking", "redacted_thinking", "text"),
            replayed.map { it["type"]?.jsonPrimitive?.content },
        )
        assertEquals("reason", replayed[0]["thinking"]?.jsonPrimitive?.content)
        assertEquals("opaque-signature", replayed[0]["signature"]?.jsonPrimitive?.content)
        assertEquals("opaque-redacted", replayed[1]["data"]?.jsonPrimitive?.content)
        assertEquals("answer", replayed[2]["text"]?.jsonPrimitive?.content)
    }

    /**
     * 文档：Thinking Mode → Input and Output Parameters / Tool Calls。
     * https://api-docs.deepseek.com/guides/thinking_mode.md#L45
     * https://api-docs.deepseek.com/guides/thinking_mode.md#L136
     * 文档：Using the Anthropic API → Returning tool results / Message Fields。
     * https://api-docs.deepseek.com/guides/anthropic_api.md#L148
     * https://api-docs.deepseek.com/guides/anthropic_api.md#L171-L172
     * 行为：开源模型返回可读、无 signature 的 thinking 时，后续请求必须原样带回这段思维链，
     * 不能因为它没有 Anthropic 的加密签名就丢弃，也不能伪造 signature。
     */
    @Test
    fun `unsigned open model thinking survives streaming and replay`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"9.11 is greater than 9.8 after comparing integer parts."}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |content_block_start
            |{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"9.8"}}
            |content_block_stop
            |{"type":"content_block_stop","index":1}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val first = api.execute(LlmCall(listOf(user("9.11 and 9.8, which is greater?"))))
            .toList()
            .completed()
        val reasoning = first.content.first() as LlmOutputContent.Reasoning
        val rawThinking = "9.11 is greater than 9.8 after comparing integer parts."

        assertEquals(rawThinking, reasoning.text)
        assertEquals(null, reasoning.signature)

        api.execute(
            LlmCall(
                messages = listOf(
                    user("9.11 and 9.8, which is greater?"),
                    LlmMessage.Assistant(first.content),
                    user("explain"),
                ),
            ),
        ).toList()

        val replayedThinking = requestBodies.last().messages()
            .single { it.role() == "assistant" }
            .content()
            .first { it["type"]?.jsonPrimitive?.content == "thinking" }

        assertEquals(rawThinking, replayedThinking["thinking"]?.jsonPrimitive?.content)
        assertFalse(replayedThinking.containsKey("signature"))
    }

    /**
     * 文档：Thinking Mode → Tool Calls。
     * https://api-docs.deepseek.com/guides/thinking_mode.md#L136
     * 文档：Using the Anthropic API → Returning tool results。
     * https://api-docs.deepseek.com/guides/anthropic_api.md#L148
     * 行为：带 tools 时，开源模型的无签名 thinking 也必须随 tool_use 完整回传，
     * 不能因为缺少 signature 就丢掉思维链或伪造签名。
     */
    @Test
    fun `unsigned open model thinking survives a tool round trip`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"I should check the weather before answering."}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |content_block_start
            |{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_01","name":"get_weather","input":{}}}
            |content_block_delta
            |{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"location\":"}}
            |content_block_delta
            |{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\"Shanghai\"}"}}
            |content_block_stop
            |{"type":"content_block_stop","index":1}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":3}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val tool = LlmTool(
            name = "get_weather",
            parameters = buildJsonObject { put("type", "object") },
        )
        val first = api.execute(
            LlmCall(
                messages = listOf(user("weather?")),
                tools = listOf(tool),
            ),
        ).toList().completed()
        val call = first.content.filterIsInstance<LlmOutputContent.ToolCall>().single()

        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(first.content),
                    LlmMessage.ToolResult(
                        callId = call.callId,
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                ),
                tools = listOf(tool),
            ),
        ).toList()

        val assistant = requestBodies.last().messages()
            .single { it.role() == "assistant" }
            .content()
        val thinking = assistant
            .single { it["type"]?.jsonPrimitive?.content == "thinking" }

        assertEquals(
            "I should check the weather before answering.",
            thinking["thinking"]?.jsonPrimitive?.content,
        )
        assertFalse(thinking.containsKey("signature"))
        assertEquals(
            call.callId,
            assistant.single { it["type"]?.jsonPrimitive?.content == "tool_use" }["id"]
                ?.jsonPrimitive
                ?.content,
        )
    }

    /**
     * 文档：Parallel tool use → Execution semantics。
     * https://platform.claude.com/docs/en/agents-and-tools/tool-use/parallel-tool-use.md#L39-L43
     * 行为：一个 assistant turn 的多个 tool_use 必须按 index 聚合，交错到达的 delta
     * 不能串到别的工具；下一请求要为每个 call 返回匹配的 tool_result。
     */
    @Test
    fun `parallel tool calls keep their ids inputs and results`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_01","name":"get_weather","input":{}}}
            |content_block_start
            |{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_02","name":"get_time","input":{}}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"location\":"}}
            |content_block_delta
            |{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"timezone\":"}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"Shanghai\"}"}}
            |content_block_delta
            |{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\"Asia/Shanghai\"}"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |content_block_stop
            |{"type":"content_block_stop","index":1}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":4}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val weather = LlmTool(
            name = "get_weather",
            parameters = buildJsonObject { put("type", "object") },
        )
        val time = LlmTool(
            name = "get_time",
            parameters = buildJsonObject { put("type", "object") },
        )
        val first = api.execute(
            LlmCall(
                messages = listOf(user("weather and time?")),
                tools = listOf(weather, time),
            ),
        ).toList().completed()
        val calls = first.content.filterIsInstance<LlmOutputContent.ToolCall>()

        assertEquals(listOf("toolu_01", "toolu_02"), calls.map { it.callId })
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
                tools = listOf(weather, time),
            ),
        ).toList()

        val body = requestBodies.last()
        val results = body.messages().last().content()

        assertEquals(listOf("tool_result", "tool_result"), results.map { it["type"]?.jsonPrimitive?.content })
        assertEquals(
            listOf("toolu_01", "toolu_02"),
            results.map { it["tool_use_id"]?.jsonPrimitive?.content },
        )
        assertEquals(2, body["tools"]!!.jsonArray.size)
    }

    /**
     * 文档：Streaming messages → Content block delta types → Input JSON delta。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L368-L372
     * 行为：partial_json 可以在转义序列、Unicode 字符和数字中间切开；
     * 必须先完整拼接再解析，不能在每个 delta 上独立解析。
     */
    @Test
    fun `tool input fragments can split inside escapes unicode and numbers`() = withMessagesApi(
        response = toolUseResponse(
            id = "toolu_01",
            name = "remember",
            fragments = listOf(
                "{\"text\":\"",
                "你",
                "好\\",
                "n世界\",\"count\":1",
                "2}",
            ),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("remember")))).toList().completed()
        val call = result.content.single() as LlmOutputContent.ToolCall

        assertEquals(
            "你好\n世界",
            call.arguments.jsonObject["text"]?.jsonPrimitive?.content,
        )
        assertEquals("12", call.arguments.jsonObject["count"]?.jsonPrimitive?.content)
    }

    /**
     * 文档：Prompt caching → Explicit cache breakpoints / What can be cached。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L545-L553
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L635-L645
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L575-L584
     * 行为：显式缓存按 tools → system → messages 放置；断点应落在稳定前缀，而不是最新 user 输入。
     */
    @Test
    fun `explicit cache breakpoints cover stable tool system and history prefixes`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("stable history"),
                    assistant("stable answer"),
                    user("current question"),
                ),
                system = "stable system prompt",
                tools = listOf(
                    LlmTool(
                        name = "lookup",
                        parameters = buildJsonObject { put("type", "object") },
                    ),
                ),
            ),
        ).toList()

        val body = requestBodies.single()
        val system = body["system"]!!.jsonArray.single().jsonObject
        val tool = body["tools"]!!.jsonArray.single().jsonObject
        val messages = body.messages()
        val stableAssistant = messages.single { it.role() == "assistant" }
        val currentUser = messages.last()

        assertEquals("ephemeral", system.cacheControl())
        assertEquals("ephemeral", tool.cacheControl())
        assertEquals("ephemeral", stableAssistant.content().last().cacheControl())
        assertTrue(currentUser.content().none { it.cacheControl() != null })
        assertTrue(countCacheControl(body) <= 4, "显式缓存断点不能超过 4 个")
    }

    /**
     * 文档：Prompt caching → What cannot be cached。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L647-L651
     * 行为：thinking / redacted_thinking 不能直接带 cache_control，断点必须回退到可缓存块。
     */
    @Test
    fun `cache breakpoint skips thinking blocks`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("stable history"),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.Reasoning(
                                sourceFormat = ModelApiFormat.ANTHROPIC_MESSAGES,
                                text = "reason",
                                signature = "signature",
                            ),
                            LlmOutputContent.Reasoning(
                                sourceFormat = ModelApiFormat.ANTHROPIC_MESSAGES,
                                text = "",
                                opaque = buildJsonObject {
                                    put("type", "redacted_thinking")
                                    put("data", "opaque")
                                },
                            ),
                        ),
                    ),
                    user("current question"),
                ),
            ),
        ).toList()

        val messages = requestBodies.single().messages()
        val assistant = messages.single { it.role() == "assistant" }
        val stableUser = messages.first { it.role() == "user" }

        assertTrue(assistant.content().none { it.cacheControl() != null })
        assertEquals("ephemeral", stableUser.content().single().cacheControl())
    }

    /**
     * 文档：Prompt caching → What cannot be cached。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L647-L657
     * 行为：空 text block 不能作为 cache_control 目标，断点要回退到非空可缓存块。
     */
    @Test
    fun `cache breakpoint does not target empty text blocks`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("stable history"),
                    assistant(""),
                    user("current question"),
                ),
            ),
        ).toList()

        val messages = requestBodies.single().messages()
        val emptyAssistant = messages.single { it.role() == "assistant" }
        val stableUser = messages.first { it.role() == "user" }

        assertEquals("", emptyAssistant.content().single().text())
        assertTrue(emptyAssistant.content().none { it.cacheControl() != null })
        assertEquals("ephemeral", stableUser.content().single().cacheControl())
    }

    /**
     * 文档：Prompt caching → What can be cached / Caching with thinking blocks。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L635-L645
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L721-L750
     * 行为：tool round-trip 的稳定前缀应包含 tool_result，并在 tool_result 上放置显式断点。
     */
    @Test
    fun `cache breakpoint advances to the stable tool result`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.ToolCall(
                                callId = "toolu_01",
                                name = "get_weather",
                                arguments = buildJsonObject { put("location", "Shanghai") },
                            ),
                        ),
                    ),
                    LlmMessage.ToolResult(
                        callId = "toolu_01",
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                ),
            ),
        ).toList()

        val messages = requestBodies.single().messages()
        val toolResult = messages.last().content().single()

        assertEquals("tool_result", toolResult["type"]?.jsonPrimitive?.content)
        assertEquals("ephemeral", toolResult.cacheControl())
    }

    /**
     * 文档：Prompt caching → What can be cached / What cannot be cached。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L643-L651
     * 文档：Prompt caching → Caching with thinking blocks。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L721-L725
     * 行为：thinking 不能直接带 cache_control，但后面的 tool_use 可以作为断点，
     * 让 thinking 作为稳定前缀的一部分被缓存。
     */
    @Test
    fun `cache breakpoint after thinking targets the following tool use`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.Reasoning(
                                sourceFormat = ModelApiFormat.ANTHROPIC_MESSAGES,
                                text = "I should call the weather tool.",
                                signature = "signature",
                            ),
                            LlmOutputContent.ToolCall(
                                callId = "toolu_01",
                                name = "get_weather",
                                arguments = buildJsonObject { put("location", "Shanghai") },
                            ),
                        ),
                    ),
                    user("current question"),
                ),
            ),
        ).toList()

        val assistant = requestBodies.single().messages()
            .single { it.role() == "assistant" }
            .content()
        val thinking = assistant.single { it["type"]?.jsonPrimitive?.content == "thinking" }
        val toolUse = assistant.single { it["type"]?.jsonPrimitive?.content == "tool_use" }

        assertEquals(null, thinking.cacheControl())
        assertEquals("ephemeral", toolUse.cacheControl())
    }

    /**
     * 文档：Handle tool calls → Important formatting requirements。
     * https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls.md#L77-L81
     * 文档：Prompt caching → Caching with thinking blocks。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L747-L757
     * 行为：tool_result 后即使还有 text，断点也必须停在 tool_result，
     * 不能把每次都可能变化的后续 text 也纳入缓存前缀。
     */
    @Test
    fun `cache breakpoint stays on tool result before following text`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                messages = listOf(
                    user("weather?"),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.ToolCall(
                                callId = "toolu_01",
                                name = "get_weather",
                                arguments = buildJsonObject { put("location", "Shanghai") },
                            ),
                        ),
                    ),
                    LlmMessage.ToolResult(
                        callId = "toolu_01",
                        content = listOf(LlmInputContent.Text("sunny")),
                    ),
                    user("What should I wear?"),
                ),
            ),
        ).toList()

        val finalUserTurn = requestBodies.single().messages().last().content()
        val toolResult = finalUserTurn
            .single { it["type"]?.jsonPrimitive?.content == "tool_result" }
        val text = finalUserTurn
            .single { it["type"]?.jsonPrimitive?.content == "text" }

        assertEquals("ephemeral", toolResult.cacheControl())
        assertEquals(null, text.cacheControl())
    }

    /**
     * 文档：Prompt caching → Common mistake: Breakpoint on content that changes every request。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L575-L584
     * 行为：只有一个最新的 user 文本时，没有可复用的稳定前缀，不应创建缓存断点。
     */
    @Test
    fun `single current user message has no cache breakpoint`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, requestBodies ->
        api.execute(LlmCall(listOf(user("timestamp: 2026-12-07")))).toList()

        assertEquals(0, countCacheControl(requestBodies.single()))
    }

    /**
     * 文档：Prompt caching → Tracking cache performance。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md#L686-L692
     * 行为：message_start 与 message_delta 中的缓存 usage 必须合并，
     * 不能丢掉 cache_creation_input_tokens 或 cache_read_input_tokens。
     */
    @Test
    fun `cache usage survives message start and message delta merging`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":1,"cache_creation_input_tokens":10,"cache_read_input_tokens":20}}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3,"cache_read_input_tokens":21}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()

        assertEquals(36L, result.usage.inputTokens)
        assertEquals(3L, result.usage.outputTokens)
        assertEquals(10L, result.usage.cacheCreationTokens)
        assertEquals(21L, result.usage.cacheReadTokens)
    }

    /**
     * 文档：Streaming messages → Event types → content_block_start / content_block_delta。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L325-L329
     * 行为：text block 的最终文本由 start 中的初始 text 与后续 delta 共同组成。
     */
    @Test
    fun `text block start content is kept and extended by deltas`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Hello"}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":" world"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()

        assertEquals(LlmOutputContent.Text("Hello world"), result.content.single())
    }

    /**
     * 文档：Streaming messages → Content block delta types → Input JSON delta。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L368-L378
     * 行为：多个 partial_json 片段要按顺序拼成一个对象，而不是逐片解析或保留字符串。
     */
    @Test
    fun `input json fragments reconstruct one tool input object`() = withMessagesApi(
        response = toolUseResponse(
            id = "toolu_01",
            name = "get_weather",
            fragments = listOf(
                "",
                "{\"location\":",
                "\"San Francisco, CA\"}",
            ),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("weather?")))).toList().completed()
        val call = result.content.single() as LlmOutputContent.ToolCall

        assertEquals(
            "San Francisco, CA",
            call.arguments.jsonObject["location"]?.jsonPrimitive?.content,
        )
    }

    /**
     * 文档：Streaming messages → Content block delta types → Input JSON delta。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L368-L372
     * 行为：final tool_use.input 始终是 object；即使没有参数增量，也必须得到空对象。
     */
    @Test
    fun `tool use without argument deltas still ends with an object input`() = withMessagesApi(
        response = toolUseResponse(
            id = "toolu_01",
            name = "get_time",
            fragments = emptyList(),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("time?")))).toList().completed()
        val call = result.content.single() as LlmOutputContent.ToolCall

        assertEquals(emptyMap(), call.arguments.jsonObject)
    }

    /**
     * 文档：Streaming messages → Event types / Full HTTP stream response。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L325-L330
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L411-L421
     * 行为：缺少起始 message_start 的流不能被视为完整响应。
     */
    @Test
    fun `stream without message start is never reported complete`() = withMessagesApi(
        response = sse(
            """
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val outcome = runCatching {
            api.execute(LlmCall(listOf(user("hi")))).toList()
        }
        val reportedSuccess = outcome.getOrNull()
            ?.any { it is LlmEvent.Completed } == true

        assertFalse(reportedSuccess, "缺少 message_start 时不能报告成功")
    }

    /**
     * 文档：Streaming messages → Event types / Full HTTP stream response。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L325-L330
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L413-L421
     * 行为：每个 content block 都必须收到 content_block_stop 才算完整。
     */
    @Test
    fun `stream without content block stop is never reported complete`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val outcome = runCatching {
            api.execute(LlmCall(listOf(user("hi")))).toList()
        }
        val reportedSuccess = outcome.getOrNull()
            ?.any { it is LlmEvent.Completed } == true

        assertFalse(reportedSuccess, "缺少 content_block_stop 时不能报告成功")
    }

    /**
     * 文档：Streaming messages → Event types；Create a Message → Returns → stop_reason。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L329
     * https://platform.claude.com/docs/en/api/messages/create.md#L4109
     * 行为：一个流可以有多个 message_delta；后续只带 usage 的 delta
     * 不能清空此前已经确定的 stop_reason。
     */
    @Test
    fun `usage only message delta does not erase stop reason`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}
            |message_delta
            |{"type":"message_delta","delta":{},"usage":{"output_tokens":2}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()

        assertEquals("end_turn", result.finishReason)
        assertEquals(2L, result.usage.outputTokens)
    }

    /**
     * 文档：Streaming messages → Event types；Full HTTP stream response。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L325-L330
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L405-L423
     * 行为：缺少最终 message_stop 的流不能被报告为成功完成。
     */
    @Test
    fun `stream without message stop is never reported complete`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val outcome = runCatching {
            api.execute(LlmCall(listOf(user("hi")))).toList()
        }
        val reportedSuccess = outcome.getOrNull()
            ?.any { it is LlmEvent.Completed } == true

        assertFalse(reportedSuccess, "缺少 message_stop 时不能报告成功")
    }

    /**
     * 文档：Create a Message → Returns → stop_reason。
     * https://platform.claude.com/docs/en/api/messages/create.md#L4095-L4109
     * 行为：流式响应中 stop_reason 在 message_start 为 null，之后成功完成时必须非 null。
     */
    @Test
    fun `stream without a stop reason is not a successful completion`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val outcome = runCatching {
            api.execute(LlmCall(listOf(user("hi")))).toList()
        }
        val completedWithoutStopReason = outcome.getOrNull()
            ?.filterIsInstance<LlmEvent.Completed>()
            ?.any { it.result.finishReason == null } == true

        assertFalse(completedWithoutStopReason, "成功完成时 stop_reason 不能为 null")
    }

    /**
     * 文档：Streaming messages → Error events。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L340-L349
     * 行为：流中 error 事件必须让调用失败，不能把已收到的文本包装成完成结果。
     */
    @Test
    fun `stream error after text aborts instead of completing`() = withMessagesApi(
        response = sse(
            """
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}
            |error
            |{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val events = mutableListOf<LlmEvent>()
        val error = assertFailsWith<AnthropicStreamException> {
            runBlocking {
                api.execute(LlmCall(listOf(user("hi")))).collect { events += it }
            }
        }

        assertEquals("overloaded_error: Overloaded", error.message)
        assertEquals(listOf<LlmEvent>(LlmEvent.TextDelta("partial")), events)
    }

    /**
     * 文档：Streaming messages → Other events。
     * https://platform.claude.com/docs/en/build-with-claude/streaming.md#L351-L353
     * 行为：未知事件类型必须被安全忽略，不能破坏后续已知事件。
     */
    @Test
    fun `unknown stream events are ignored`() = withMessagesApi(
        response = sse(
            """
            |message_start
            |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
            |future.event
            |{"type":"future.event","payload":"ignored"}
            |ping
            |{"type":"ping"}
            |content_block_start
            |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
            |content_block_delta
            |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"known"}}
            |content_block_stop
            |{"type":"content_block_stop","index":0}
            |message_delta
            |{"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            |message_stop
            |{"type":"message_stop"}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(LlmCall(listOf(user("hi")))).toList().completed()

        assertEquals(LlmOutputContent.Text("known"), result.content.single())
    }

    @Test
    fun `developer instructions fall back to user and cannot be enabled`() = withMessagesApi(
        response = completeText("ok"),
    ) { api, bodies ->
        assertFailsWith<IllegalArgumentException> { api.config.copy(useDeveloperRole = true) }
        api.execute(LlmCall(listOf(user("question"), LlmMessage.Developer("instruction")))).toList()
        val message = bodies.single().messages().single()
        assertEquals("user", message.role())
        assertEquals(listOf("question", "instruction"), message.content().map { it.text() })
    }

    private fun withMessagesApi(
        response: String,
        block: suspend (AnthropicMessagesApi, List<JsonObject>) -> Unit,
    ) {
        val requestBodies = mutableListOf<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "anthropic-messages-test-server").apply { isDaemon = true }
        }
        server.createContext("/v1/messages") { exchange ->
            requestBodies += json.parseToJsonElement(
                exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8),
            ).jsonObject
            exchange.respondSse(response)
        }
        server.start()

        val client = HttpClient(Java)
        try {
            val api = AnthropicMessagesApi(
                model = ModelConfig(
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    apiFormat = ModelApiFormat.ANTHROPIC_MESSAGES,
                ),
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

    private fun completeText(text: String): String = sse(
        """
        |message_start
        |{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}
        |content_block_start
        |{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
        |content_block_delta
        |{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}
        |content_block_stop
        |{"type":"content_block_stop","index":0}
        |message_delta
        |{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}
        |message_stop
        |{"type":"message_stop"}
        """.trimMargin(),
    )

    private fun toolUseResponse(
        id: String,
        name: String,
        fragments: List<String>,
    ): String = sse(buildString {
        appendLine("message_start")
        appendLine("""{"type":"message_start","message":{"id":"msg_1","content":[],"stop_reason":null}}""")
        appendLine("content_block_start")
        appendLine(
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"$id","name":"$name","input":{}}}""",
        )
        fragments.forEach { fragment ->
            appendLine("content_block_delta")
            appendLine(
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(fragment)}}}""",
            )
        }
        appendLine("content_block_stop")
        appendLine("""{"type":"content_block_stop","index":0}""")
        appendLine("message_delta")
        appendLine("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":1}}""")
        append("message_stop\n{\"type\":\"message_stop\"}")
    })

    private fun user(text: String) =
        LlmMessage.User(listOf(LlmInputContent.Text(text)))

    private fun assistant(text: String) =
        LlmMessage.Assistant(listOf(LlmOutputContent.Text(text)))

    private fun List<LlmEvent>.completed() =
        filterIsInstance<LlmEvent.Completed>().single().result

    private fun JsonObject.messages() =
        this["messages"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.role() =
        this["role"]?.jsonPrimitive?.content

    private fun JsonObject.content() =
        this["content"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.text() =
        this["text"]?.jsonPrimitive?.content

    private fun JsonObject.cacheControl() =
        this["cache_control"]?.jsonObject
            ?.get("type")
            ?.jsonPrimitive
            ?.content

    private fun countCacheControl(element: JsonElement): Int = when (element) {
        is JsonObject -> element.entries.sumOf { (key, value) ->
            (if (key == "cache_control") 1 else 0) + countCacheControl(value)
        }

        is kotlinx.serialization.json.JsonArray -> element.sumOf(::countCacheControl)
        else -> 0
    }

    private fun HttpExchange.respondSse(body: String) {
        responseHeaders.add("Content-Type", "text/event-stream")
        sendResponseHeaders(200, 0)
        responseBody.use {
            it.write(body.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun sse(events: String): String = buildString {
        val lines = events.lineSequence().filter { it.isNotBlank() }.toList()
        require(lines.size % 2 == 0) { "SSE fixture must contain event/data pairs" }
        for (index in lines.indices step 2) {
            append("event: ${lines[index]}\n")
            append("data: ${lines[index + 1]}\n\n")
        }
    }
}
