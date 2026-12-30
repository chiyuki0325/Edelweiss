package ink.chyk.edelweiss.llm.responses

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.timeline.requestInput
import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

/**
 * Responses 协议的关键行为契约。
 *
 * 用例依据 OpenAI Responses API 的流式事件文档和 Open Responses 规范编写，
 * 不把当前实现的行为当作预期。覆盖的都是会悄悄破坏 agent 上下文的场景：
 * 流在哪里结束、哪些输出必须实时透传，以及下一轮怎样才能原样带上模型上下文。
 *
 * 文档来源索引（2026-12-06 核实）：
 * - OAI-OPENAPI:
 *   https://github.com/openai/openai-openapi/blob/d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a/openapi.yaml
 * - OAI-STREAMING:
 *   https://developers.openai.com/api/docs/guides/streaming-responses
 * - OAI-CONVERSATION:
 *   https://developers.openai.com/api/docs/guides/conversation-state
 * - OR-SPEC:
 *   https://github.com/openresponses/openresponses/blob/dce9ddb91921427c2ba06901c7dfaf0cc7056799/src/specifications/2026-04-24.mdx
 * - OR-EVENTS:
 *   https://github.com/openresponses/openresponses/blob/dce9ddb91921427c2ba06901c7dfaf0cc7056799/schema/events.tsp
 * - OR-ITEMS:
 *   https://github.com/openresponses/openresponses/blob/dce9ddb91921427c2ba06901c7dfaf0cc7056799/schema/items.tsp
 * - WHATWG-SSE:
 *   https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation
 */
class ResponsesApiBehaviorTest {
    private val json = Json

    @Test
    fun `reopened session replays the original output items and adds the result`(@TempDir dir: Path) {
        val output = json.parseToJsonElement(
            """
            [
              {"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"opaque"},
              {"type":"message","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"one","annotations":[{"extra":null}]}]},
              {"type":"message","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"two"}]},
              {"type":"function_call","call_id":"a","id":"fc_1","name":"weather","arguments":"{  \"city\": \"沈阳\" }","vendor":{"extra":42}}
            ]
            """.trimIndent()
        ).jsonArray
        val response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":$output}}
            """.trimMargin()
        )
        withResponsesApi(response) { api, bodies ->
            val file = dir.resolve("session.db").toString()
            val session = SqliteSession("snow", openDatabase(file))
            val observed = listOf(user("weather?"), user("沈阳"))
            session.append(observed.map(ModelItem::fromJson))
            val result = api.execute(LlmCall(session.context(api.config.model).input())).toList().completed()
            session.appendOutput(api.config.model, result.output)

            val restored = SqliteSession("snow", openDatabase(file))
            val pending = restored.history().last().entry as ModelItem
            val call = pending.decode() as ResponseItem.FunctionCall
            val reply = ResponseItem.FunctionCallOutput(call.callId, "晴")
            restored.append(ModelItem.of(reply))
            api.execute(LlmCall(restored.context(api.config.model).input())).toList()

            val replay = bodies.last().getValue("input").jsonArray
            assertEquals(JsonArray(observed + output + reply.toJson()), replay)
        }
    }

    @Test
    fun `completed items retain their output order when terminal output is absent`() = withResponsesApi(
        response = sse(
            """
            |response.output_item.done
            |{"type":"response.output_item.done","output_index":1,"item":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done"}]}}
            |response.output_item.done
            |{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","encrypted_content":"opaque","summary":[]}}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed"}}
            """.trimMargin()
        )
    ) { api, _ ->
        val result = api.execute(question("hi")).toList().completed()
        assertEquals(listOf("reasoning", "message"), result.output.map { it.itemType() })
        assertEquals("opaque", result.output.first().getValue("encrypted_content").jsonPrimitive.content)
    }

    @Test
    fun `old protocol reasoning stays local when resuming a conversation`() = withResponsesApi(
        response = completeRefusal("ok"),
    ) { api, bodies ->
        val history = LlmMessage.Assistant(
            listOf(
                LlmOutputContent.Reasoning(ModelApiFormat.CHAT_COMPLETIONS, "old reasoning", "opaque"),
                LlmOutputContent.Reasoning(ModelApiFormat.ANTHROPIC_MESSAGES, "old thinking", "signature"),
                LlmOutputContent.Text("visible"),
            ),
        )
        api.execute(LlmCall(listOf(history).requestInput())).toList()

        val input = bodies.single().jsonObject.getValue("input").jsonArray
        assertEquals(1, input.size)
        val block = input.first().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("visible", block.getValue("text").jsonPrimitive.content)
    }

    /**
     * 来源：OR-SPEC#Streaming HTTP Responses。
     * 依据：流必须包含 completed、failed 或 incomplete 之一作为终态事件。
     */
    @Test
    fun `stream without a terminal response event must not look successful`() = withResponsesApi(
        response = sse(
            """
            |response.output_text.delta
            |{"type":"response.output_text.delta","delta":"partial"}
            |[DONE]
            """.trimMargin(),
        ),
    ) { api, _ ->
        val outcome = runCatching {
            api.execute(question("hi")).toList()
        }

        val reportedSuccess = outcome.getOrNull()?.any { it is LlmEvent.Completed } == true
        assertFalse(reportedSuccess, "缺少 response.completed/failed/incomplete 时不能报告成功")
    }

    /**
     * 来源：OAI-OPENAPI#ResponseReasoningTextDeltaEvent。
     * 依据：reasoning_text.delta 携带原始推理文本增量，应实时透传。
     */
    @Test
    fun `raw reasoning deltas are streamed`() = withResponsesApi(
        response = sse(
            """
            |response.reasoning_text.delta
            |{"type":"response.reasoning_text.delta","delta":"thinking"}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","summary":[],"content":[{"type":"reasoning_text","text":"thinking"}]},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"answer"}]}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val events = api.execute(question("hi")).toList()

        assertEquals(
            listOf("thinking"),
            events.filterIsInstance<LlmEvent.ReasoningDelta>().map { it.text },
        )
        assertEquals(
            "thinking",
            events.completed().output.first().getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
        )
    }

    /**
     * 来源：OAI-OPENAPI#ResponseFunctionCallArgumentsDeltaEvent、#FunctionCall。
     * 依据：多个 arguments.delta 按 output_index 归入同一函数调用，最终得到完整 JSON 参数。
     */
    @Test
    fun `function call deltas reconstruct one tool call`() = withResponsesApi(
        response = sse(
            """
            |response.output_item.added
            |{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","call_id":"call_1","name":"get_weather","arguments":""}}
            |response.function_call_arguments.delta
            |{"type":"response.function_call_arguments.delta","output_index":0,"delta":"{\"city\":"}
            |response.function_call_arguments.delta
            |{"type":"response.function_call_arguments.delta","output_index":0,"delta":"\"Shanghai\"}"}
            |response.output_item.done
            |{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","call_id":"call_1","name":"get_weather","arguments":"{\"city\":\"Shanghai\"}"}}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","call_id":"call_1","name":"get_weather","arguments":"{\"city\":\"Shanghai\"}"}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val llmCall = LlmCall(
            input = JsonArray(listOf(user("weather?"))),
            tools = listOf(
                LlmTool(
                    name = "get_weather",
                    parameters = Json.parseToJsonElement(
                        """{"type":"object","properties":{"city":{"type":"string"}}}""",
                    ).jsonObject,
                ),
            ),
        )
        val events = api.execute(llmCall).toList()

        val call = checkNotNull(events.completed().output.single().functionCall())
        assertEquals("call_1", call.callId)
        assertEquals("get_weather", call.name)
        assertEquals("Shanghai", json.parseToJsonElement(call.arguments).jsonObject["city"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("{\"city\":", "\"Shanghai\"}"),
            events.filterIsInstance<LlmEvent.ToolCallDelta>()
                .map { it.argumentsDelta }
                .filter { it.isNotEmpty() },
        )
    }

    /**
     * 来源：OAI-OPENAPI#Message.content、#OutputContent、#MessagePhase；OR-ITEMS#Message。
     * 依据：一个 message item 的 content 是有序数组，回放时应保持块数与所属 message 不变。
     */
    @Test
    fun `one assistant message keeps its phase and content parts on replay`() = withResponsesApi(
        response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"id":"msg_1","type":"message","role":"assistant","phase":"commentary","status":"completed","content":[{"type":"output_text","text":"first"},{"type":"output_text","text":"second"}]}]}}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val first = api.execute(question("inspect")).toList().completed()

        api.execute(
            LlmCall(
                input = JsonArray(listOf(user("inspect")) + first.output + user("continue")),
            ),
        ).toList()

        val assistant = requestBodies.last().jsonObject["input"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["role"]?.jsonPrimitive?.content == "assistant" }
        assertEquals("commentary", assistant["phase"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("first", "second"),
            assistant["content"]!!.jsonArray.map {
                it.jsonObject["text"]?.jsonPrimitive?.content
            },
        )
    }

    /**
     * 来源：OAI-OPENAPI#ResponseErrorEvent；OR-SPEC#Errors；OR-SPEC#Streaming HTTP Responses。
     * 依据：流中任何错误都必须失败，不能把此前已经流出的部分文本包装成完成结果。
     */
    @Test
    fun `stream error after text delta never completes`() = withResponsesApi(
        response = sse(
            """
            |response.output_text.delta
            |{"type":"response.output_text.delta","delta":"partial"}
            |error
            |{"type":"error","code":"server_error","message":"failed midway","param":null}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val events = mutableListOf<LlmEvent>()

        val error = assertFailsWith<ResponsesStreamException> {
            api.execute(question("hi")).collect { events += it }
        }
        assertEquals("failed midway", error.message)
        assertEquals(listOf<LlmEvent>(LlmEvent.TextDelta("partial")), events)
    }

    /**
     * 来源：OAI-OPENAPI#ResponseFailedEvent；OR-SPEC#Errors。
     * 依据：response.failed 是终态，已流出的文本不能掩盖失败。
     */
    @Test
    fun `failed terminal after text delta never completes`() = withResponsesApi(
        response = sse(
            """
            |response.output_text.delta
            |{"type":"response.output_text.delta","delta":"partial"}
            |response.failed
            |{"type":"response.failed","response":{"status":"failed","error":{"code":"server_error","message":"failed midway"},"output":[]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val events = mutableListOf<LlmEvent>()

        val error = assertFailsWith<ResponsesStreamException> {
            api.execute(question("hi")).collect { events += it }
        }
        assertEquals("failed midway", error.message)
        assertEquals(listOf<LlmEvent>(LlmEvent.TextDelta("partial")), events)
    }

    /**
     * 来源：OAI-CONVERSATION；OAI-OPENAPI#ReasoningItem、#ResponseReasoningSummaryTextDeltaEvent。
     * 依据：stateless 推理请求要保留 output 数组中的 reasoning item 和 encrypted_content。
     */
    @Test
    fun `reasoning summary streams and opaque data survives replay`() = withResponsesApi(
        response = sse(
            """
            |response.reasoning_summary_text.delta
            |{"type":"response.reasoning_summary_text.delta","delta":"checked"}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"id":"rs_1","type":"reasoning","status":"completed","summary":[{"type":"summary_text","text":"checked"}],"encrypted_content":"opaque-token"},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done"}]}]}}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        val events = api.execute(question("inspect")).toList()
        val first = events.completed()
        assertEquals(listOf("checked"), events.filterIsInstance<LlmEvent.ReasoningDelta>().map { it.text })

        api.execute(
            LlmCall(
                input = JsonArray(listOf(user("inspect")) + first.output + user("continue")),
            ),
        ).toList()

        val replayed = requestBodies.last().jsonObject["input"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "reasoning" }
        assertEquals("rs_1", replayed["id"]?.jsonPrimitive?.content)
        assertEquals("opaque-token", replayed["encrypted_content"]?.jsonPrimitive?.content)
    }

    /**
     * 来源：OAI-OPENAPI#ResponseIncompleteEvent。
     * 依据：response.incomplete 是正常终态，需保留 status=incomplete 和已有 output。
     */
    @Test
    fun `incomplete terminal event remains inspectable`() = withResponsesApi(
        response = sse(
            """
            |response.incomplete
            |{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"partial answer"}]}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(question("hi")).toList().completed()

        assertEquals("incomplete", result.finishReason)
        assertEquals(ContentItem.OutputText("partial answer"), result.messageBlock())
    }

    /**
     * 来源：OR-SPEC#Streaming HTTP Responses。
     * 依据：终态事件之后允许发送 [DONE]，客户端必须接受。
     */
    @Test
    fun `done marker after a terminal event is accepted`() = withResponsesApi(
        response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done"}]}]}}
            """.trimMargin(),
        ) + "data: [DONE]\n\n",
    ) { api, _ ->
        val result = api.execute(question("hi")).toList().completed()

        assertEquals(ContentItem.OutputText("done"), result.messageBlock())
    }

    /**
     * 来源：WHATWG-SSE#Event stream interpretation。
     * 依据：以冒号开头的行是注释；同一事件的多行 data 以换行拼接。
     */
    @Test
    fun `sse comments and multiline data are accepted`() = withResponsesApi(
        response = """
            |: keepalive
            |event: response.completed
            |data: {"type":"response.completed",
            |data: "response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"split"}]}]}}
            |
            |
        """.trimMargin(),
    ) { api, _ ->
        val result = api.execute(question("hi")).toList().completed()

        assertEquals(ContentItem.OutputText("split"), result.messageBlock())
    }

    /**
     * 来源：OR-SPEC#Extending Items、#Extending streaming events。
     * 依据：未知流事件可以跳过，终态的扩展条目仍需保留。
     */
    @Test
    fun `unknown stream events are ignored and unknown output items are retained`() = withResponsesApi(
        response = sse(
            """
            |acme:trace
            |{"type":"acme:trace","detail":"ignored"}
            |response.output_item.added
            |{"type":"response.output_item.added","output_index":0,"item":{"type":"acme:search_result","id":"acme_1"}}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"acme:search_result","id":"acme_1"},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"known"}]}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val result = api.execute(question("hi")).toList().completed()

        assertEquals(listOf("acme:search_result", "message"), result.output.map { it.itemType() })
        assertEquals(ContentItem.OutputText("known"), result.messageBlock())
    }

    /**
     * 来源：OAI-OPENAPI#Response.output；OR-SPEC#Items are streamable。
     * 依据：output 是有序 item 数组，并行工具调用必须按 output_index/数组顺序分别保留。
     */
    @Test
    fun `parallel function calls keep their output order`() = withResponsesApi(
        response = sse(
            """
            |response.output_item.added
            |{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","call_id":"call_a","name":"first","arguments":""}}
            |response.output_item.added
            |{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_b","name":"second","arguments":""}}
            |response.output_item.done
            |{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","call_id":"call_a","name":"first","arguments":"{\"n\":1}"}}
            |response.output_item.done
            |{"type":"response.output_item.done","output_index":1,"item":{"type":"function_call","call_id":"call_b","name":"second","arguments":"{\"n\":2}"}}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","call_id":"call_a","name":"first","arguments":"{\"n\":1}"},{"type":"function_call","call_id":"call_b","name":"second","arguments":"{\"n\":2}"}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val calls = api.execute(question("run both")).toList()
            .completed()
            .output.mapNotNull { it.functionCall() }

        assertEquals(listOf("call_a", "call_b"), calls.map { it.callId })
        assertEquals(listOf("first", "second"), calls.map { it.name })
    }

    /**
     * 来源：OAI-OPENAPI#FunctionCallOutputItemParam。
     * 依据：function_call_output.output 可以是文本、图片或文件内容数组，不能压平成字符串。
     */
    @Test
    fun `tool result images stay structured in the next request`() = withResponsesApi(
        response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"seen"}]}]}}
            """.trimMargin(),
        ),
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                input = listOf(
                    LlmMessage.User(listOf(LlmInputContent.Text("look"))),
                    LlmMessage.Assistant(
                        listOf(
                            LlmOutputContent.ToolCall(
                                callId = "call_1",
                                name = "capture",
                                arguments = buildJsonObject { put("source", "camera") },
                            ),
                        ),
                    ),
                    LlmMessage.ToolResult(
                        callId = "call_1",
                        content = listOf(
                            LlmInputContent.Text("frame"),
                            LlmInputContent.Image("https://example.test/frame.png", ImageDetail.HIGH),
                        ),
                    ),
                ).requestInput(),
            ),
        ).toList()

        val output = requestBodies.single().jsonObject["input"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "function_call_output" }["output"]!!
            .jsonArray
            .map { it.jsonObject }
        assertEquals("input_text", output[0]["type"]?.jsonPrimitive?.content)
        assertEquals("input_image", output[1]["type"]?.jsonPrimitive?.content)
        assertEquals("high", output[1]["detail"]?.jsonPrimitive?.content)
    }

    /**
     * 来源：OR-SPEC#tool_choice。
     * 依据：none 禁止模型调用工具，但 tools 定义仍留在请求中供上下文使用。
     */
    @Test
    fun `tool choice none is sent with the tool definitions intact`() = withResponsesApi(
        response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"no tool"}]}]}}
            """.trimMargin(),
        ),
        toolChoice = ToolChoice.NONE,
    ) { api, requestBodies ->
        api.execute(
            LlmCall(
                input = JsonArray(listOf(user("answer directly"))),
                tools = listOf(
                    LlmTool(
                        name = "lookup",
                        parameters = buildJsonObject { put("type", "object") },
                    ),
                ),
            ),
        ).toList()

        val body = requestBodies.single().jsonObject
        assertEquals("none", body["tool_choice"]?.jsonPrimitive?.content)
        assertEquals("lookup", body["tools"]!!.jsonArray.single().jsonObject["name"]?.jsonPrimitive?.content)
    }

    /**
     * 来源：OAI-OPENAPI#Message.content、#RefusalContent、#ResponseRefusalDeltaEvent；OAI-CONVERSATION。
     * 依据：完整 output 回放时，refusal 内容块必须保持 refusal 类型。
     */
    @Test
    fun `refusal streams as visible text and replays as a refusal`() = withResponsesApi(
        response = completeRefusal("I cannot help with that."),
    ) { api, requestBodies ->
        val events = api.execute(question("do it")).toList()
        val first = events.completed()
        val streamedText = events.filterIsInstance<LlmEvent.TextDelta>().joinToString("") { it.text }
        assertEquals("I cannot help with that.", streamedText)
        assertEquals(ContentItem.Refusal("I cannot help with that."), first.messageBlock())

        api.execute(
            LlmCall(
                input = JsonArray(listOf(user("do it")) + first.output + user("why not?")),
            ),
        ).toList()

        val assistant = requestBodies.last().jsonObject["input"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["role"]?.jsonPrimitive?.content == "assistant" }
        val part = assistant["content"]!!.jsonArray.single().jsonObject
        assertEquals("refusal", part["type"]?.jsonPrimitive?.content)
        assertEquals("I cannot help with that.", part["refusal"]?.jsonPrimitive?.content)
    }

    /**
     * 来源：OR-EVENTS#ResponseReasoningDeltaStreamingEvent。
     * 依据：Open Responses 用 response.reasoning.delta 表达原始推理文本增量。
     */
    @Test
    fun `open responses reasoning delta is streamed`() = withResponsesApi(
        response = sse(
            """
            |response.reasoning.delta
            |{"type":"response.reasoning.delta","delta":"provider-neutral thinking"}
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","summary":[],"content":[{"type":"reasoning_text","text":"provider-neutral thinking"}]},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"answer"}]}]}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val events = api.execute(question("hi")).toList()

        assertEquals(
            listOf("provider-neutral thinking"),
            events.filterIsInstance<LlmEvent.ReasoningDelta>().map { it.text },
        )
    }

    /**
     * 来源：OR-EVENTS#ErrorStreamingEvent。
     * 依据：Open Responses 的 error 事件把 message 放在 error 对象内。
     */
    @Test
    fun `open responses nested stream error is surfaced`() = withResponsesApi(
        response = sse(
            """
            |error
            |{"type":"error","error":{"type":"server_error","code":"server_error","message":"nested failure"}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val error = assertFailsWith<ResponsesStreamException> {
            api.execute(question("hi")).toList()
        }

        assertEquals("nested failure", error.message)
    }

    /**
     * 来源：OAI-OPENAPI#ResponseUsage。
     * 依据：input_tokens_details.cached_tokens 表示命中缓存的输入 token 数，应保留。
     */
    @Test
    fun `usage keeps cached input tokens`() = withResponsesApi(
        response = sse(
            """
            |response.completed
            |{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":20,"output_tokens":5,"input_tokens_details":{"cached_tokens":12}}}}
            """.trimMargin(),
        ),
    ) { api, _ ->
        val usage = api.execute(question("hi")).toList().completed().usage

        assertEquals(20L, usage.inputTokens)
        assertEquals(5L, usage.outputTokens)
        assertEquals(12L, usage.cacheReadTokens)
    }

    @Test
    fun `developer instructions respect the model setting without changing user roles`() {
        for ((override, expected) in listOf(null to "developer", false to "user")) {
            withResponsesApi(completeRefusal("ok"), override) { api, bodies ->
                api.execute(LlmCall(JsonArray(listOf(user("question"), inputMessage("developer", "instruction").toJson())))).toList()
                val messages = bodies.single().getValue("input").jsonArray
                assertEquals(listOf("user", expected), messages.map { it.jsonObject.getValue("role").jsonPrimitive.content })
            }
        }
    }

    private fun withResponsesApi(
        response: String,
        developerRole: Boolean? = null,
        toolChoice: ToolChoice? = null,
        block: suspend (ResponsesApi, List<JsonObject>) -> Unit,
    ) {
        val requestBodies = mutableListOf<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "responses-test-server").apply { isDaemon = true }
        }
        server.createContext("/v1/responses") { exchange ->
            requestBodies += json.parseToJsonElement(
                exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8),
            ).jsonObject
            exchange.respondSse(response)
        }
        server.start()

        val client = HttpClient(Java)
        try {
            val api = ResponsesApi(
                model = ModelConfig(
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    apiKey = "test-key",
                    model = "test-model",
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

    private fun question(text: String) = LlmCall(JsonArray(listOf(user(text))))

    private fun user(text: String) = inputMessage("user", text).toJson()

    private fun LlmResult.messageBlock() =
        LlmJson.decodeFromJsonElement<ResponseItem.Message>(output.last()).content.single()

    private fun List<LlmEvent>.completed() =
        filterIsInstance<LlmEvent.Completed>().single().result

    private fun HttpExchange.respondSse(body: String) {
        responseHeaders.add("Content-Type", "text/event-stream")
        sendResponseHeaders(200, 0)
        responseBody.use {
            it.write(body.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun sse(events: String): String = buildString {
        val lines = events.lineSequence().filter { it.isNotBlank() }.toList()
        var index = 0
        while (index < lines.size) {
            if (lines[index] == "[DONE]") {
                append("data: [DONE]\n\n")
                index++
            } else {
                append("event: ${lines[index]}\n")
                append("data: ${lines[index + 1]}\n\n")
                index += 2
            }
        }
    }

    private fun completeRefusal(refusal: String): String = sse(
        """
        |response.output_item.added
        |{"type":"response.output_item.added","output_index":0,"item":{"type":"message","role":"assistant","content":[]}}
        |response.content_part.added
        |{"type":"response.content_part.added","output_index":0,"content_index":0,"part":{"type":"refusal","refusal":""}}
        |response.refusal.delta
        |{"type":"response.refusal.delta","output_index":0,"content_index":0,"delta":"$refusal"}
        |response.refusal.done
        |{"type":"response.refusal.done","output_index":0,"content_index":0,"refusal":"$refusal"}
        |response.content_part.done
        |{"type":"response.content_part.done","output_index":0,"content_index":0,"part":{"type":"refusal","refusal":"$refusal"}}
        |response.output_item.done
        |{"type":"response.output_item.done","output_index":0,"item":{"type":"message","role":"assistant","content":[{"type":"refusal","refusal":"$refusal"}]}}
        |response.completed
        |{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"refusal","refusal":"$refusal"}]}]}}
        """.trimMargin(),
    )
}
