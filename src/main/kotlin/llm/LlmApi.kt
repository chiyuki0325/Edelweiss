package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.chatcomp.ChatCompletionsApi
import ink.chyk.edelweiss.llm.messages.AnthropicMessagesApi
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.responses.ResponsesApi
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import ink.chyk.edelweiss.util.ExecutionError
import ink.chyk.edelweiss.util.outboundHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import java.net.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

/**
 * 绑定单个模型配置的协议实现。
 *
 * 每个 `models` 配置项对应一个实例，实例只持有该模型的配置和共享传输资源，
 * 不保存对话或请求状态。
 *
 * 并发上限按实例隔离：同一个模型实例被多个 chat 复用时共享一个信号量，
 * 两个指向相同端点的模型配置则各自限流。
 */
abstract class LlmApi(
    /** 这个实现绑定的模型配置，协议、地址、凭据和并发上限都来自这里。 */
    val config: ModelConfig,
    protected val transport: SseHttpTransport,
    protected val json: Json,
    /** 按模型配置项记录每次请求。 */
    private val requestLog: ModelRequestLog? = null,
) {
    val format: ModelApiFormat get() = config.apiFormat

    private val semaphore = config.maxConcurrency?.let(::Semaphore)
    private val logger = LoggerFactory.getLogger(javaClass)

    fun execute(call: LlmCall, chatId: String? = null): Flow<LlmEvent> =
        execute(call, chatId?.let { ModelRequest(it) })

    internal fun execute(call: LlmCall, request: ModelRequest?): Flow<LlmEvent> = flow {
        if (requestLog != null) requireNotNull(request) { "Model request requires a chat ID" }
        val startedAt = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
        logger.info(
            "LLM request: model={} apiFormat={} apiBaseUrl={} messages={} tools={} timeoutSec={}",
            config.model, format, config.apiBaseUrl, call.messages.size, call.tools.size, config.timeoutSec,
        )
        var result: LlmResult? = null
        var status = RequestStatus.FAILED
        var failure: Throwable? = null
        val recordId = request?.let { requestLog?.begin(it, config.model) }
        try {
            val logged = stream(call).onEach { event ->
                if (event is LlmEvent.Completed) {
                    result = event.result
                    val usage = event.result.usage
                    logger.info(
                        "LLM response: model={} elapsedMs={} finishReason={} content={} inputTokens={} outputTokens={} cacheReadTokens={} cacheCreationTokens={}",
                        config.model, elapsedMs(), event.result.finishReason,
                        event.result.content.joinToString(",") { it::class.simpleName.orEmpty() },
                        usage.inputTokens, usage.outputTokens, usage.cacheReadTokens, usage.cacheCreationTokens,
                    )
                }
            }
            val permits = semaphore
            if (permits == null) emitAll(logged) else permits.withPermit { emitAll(logged) }
            checkNotNull(result) { "LLM stream finished without Completed event" }
            status = RequestStatus.COMPLETED
        } catch (retry: RetrySignal) {
            status = RequestStatus.RETRIED
            throw retry
        } catch (error: CancellationException) {
            status = RequestStatus.CANCELLED
            logger.info("LLM request cancelled: model={} elapsedMs={}", config.model, elapsedMs())
            throw error
        } catch (error: Exception) {
            failure = error
            logger.warn("LLM request failed: model={} elapsedMs={}", config.model, elapsedMs(), error)
            throw error
        } finally {
            if (recordId != null) {
                requestLog?.finish(recordId, status, result, failure?.let { ExecutionError.from(it, config.apiKey) })
            }
        }
    }

    internal suspend fun markRetried(request: ModelRequest) {
        requestLog?.retried(request)
    }

    /** 协议自身的请求构造与流解析；模型配置已经由实例持有。 */
    protected abstract fun stream(call: LlmCall): Flow<LlmEvent>

    companion object {
        /** 按 [ModelConfig.apiFormat] 构造对应的协议实现。 */
        fun from(
            model: ModelConfig,
            transport: SseHttpTransport,
            json: Json = LlmJson,
            requestLog: ModelRequestLog? = null,
        ): LlmApi = when (model.apiFormat) {
            ModelApiFormat.CHAT_COMPLETIONS -> ChatCompletionsApi(model, transport, json, requestLog)
            ModelApiFormat.RESPONSES -> ResponsesApi(model, transport, json, requestLog)
            ModelApiFormat.ANTHROPIC_MESSAGES -> AnthropicMessagesApi(model, transport, json, requestLog)
        }
    }
}

/** 构造供 LLM SSE 传输与 System One 复用的 Ktor [HttpClient]，由调用方负责关闭。 */
fun llmHttpClient(
    json: Json = LlmJson,
    proxy: Proxy? = null,
): HttpClient =
    // Java HttpClient 默认对明文 HTTP 发起 h2c Upgrade；Node/hono 网关会把带 Upgrade 的请求当成
    // WebSocket 握手直接回 400。LLM 网关常是明文 HTTP 反代，固定用 HTTP/1.1。
    outboundHttpClient(proxy, http1Only = true) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(json)
        }
    }

@Serializable
data class LlmCall(
    val messages: List<LlmMessage>,
    val system: String? = null,
    val tools: List<LlmTool> = emptyList(),
)

@Serializable
sealed interface LlmMessage {
    @Serializable
    @SerialName("developer")
    data class Developer(val content: String) : LlmMessage

    @Serializable
    @SerialName("user")
    data class User(
        val content: List<LlmInputContent>,
    ) : LlmMessage

    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val content: List<LlmOutputContent>,
    ) : LlmMessage

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val callId: String,
        val content: List<LlmInputContent>,
    ) : LlmMessage
}

@Serializable
sealed interface LlmInputContent {
    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
    ) : LlmInputContent

    @Serializable
    @SerialName("image")
    data class Image(
        val url: String,
        val detail: ImageDetail? = null,
    ) : LlmInputContent
}

@Serializable
enum class ImageDetail {
    LOW,
    HIGH,
}

@Serializable
sealed interface LlmOutputContent {
    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
        /** assistant message 的 commentary/final_answer 阶段，回放时原样带回。 */
        val phase: String? = null,
        /** 来源 message item 的 id，用于把同一消息的多个内容块聚合回去。 */
        val messageId: String? = null,
    ) : LlmOutputContent

    /** 模型拒绝生成时的内容；回放时使用 refusal 内容块，而不是 output_text。 */
    @Serializable
    @SerialName("refusal")
    data class Refusal(
        val refusal: String,
        val phase: String? = null,
        val messageId: String? = null,
    ) : LlmOutputContent

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(
        val sourceFormat: ModelApiFormat,
        val text: String,
        val signature: String? = null,
        val opaque: JsonObject? = null,
    ) : LlmOutputContent

    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val callId: String,
        val name: String,
        val arguments: JsonElement,
    ) : LlmOutputContent
}

@Serializable
data class LlmTool(
    val name: String,
    val parameters: JsonObject,
    val description: String? = null,
)

@Serializable
sealed interface LlmEvent {
    @Serializable
    @SerialName("textDelta")
    data class TextDelta(
        val text: String,
    ) : LlmEvent

    @Serializable
    @SerialName("reasoningDelta")
    data class ReasoningDelta(
        val text: String,
    ) : LlmEvent

    @Serializable
    @SerialName("toolCallDelta")
    data class ToolCallDelta(
        val index: Int,
        val callId: String? = null,
        val name: String? = null,
        val argumentsDelta: String = "",
    ) : LlmEvent

    @Serializable
    @SerialName("completed")
    data class Completed(
        val result: LlmResult,
    ) : LlmEvent
}

@Serializable
data class LlmResult(
    val content: List<LlmOutputContent>,
    val usage: LlmUsage = LlmUsage(),
    val finishReason: String? = null,
)

@Serializable
data class LlmUsage(
    /** 总输入 token，包含命中缓存的输入与写入缓存的输入。 */
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** 提供方明确上报的缓存写入输入；没上报时为 null。 */
    val cacheCreationTokens: Long? = null,
    /** 提供方明确上报的缓存命中输入；没上报时为 null。 */
    val cacheReadTokens: Long? = null,
)
