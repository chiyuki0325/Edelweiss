package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.chatcomp.ChatCompletionsApi
import ink.chyk.edelweiss.llm.messages.AnthropicMessagesApi
import ink.chyk.edelweiss.llm.responses.ResponsesApi
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.serialization.json.Json

/**
 * Spring 中统一持有所有模型 [LlmApi] 实例的注册表。
 *
 * 每个 `models` 配置项对应一个实例，实例内部各自限流；同一个配置项被多个 chat 使用时
 * 复用同一个实例。Agent 层按配置里的模型名从这里取用。
 */
class LlmRegistry(
    private val apis: Map<String, LlmApi>,
) {
    val all: Collection<LlmApi> get() = apis.values

    fun find(name: String): LlmApi? = apis[name]

    fun resolve(name: String): LlmApi =
        apis[name] ?: throw IllegalArgumentException("Unknown model: $name")
}

/** 按 [ModelConfig.apiFormat] 创建对应协议实现；Spring 装配和本地 demo 共用。 */
fun createLlmApi(
    model: ModelConfig,
    transport: SseHttpTransport,
    json: Json,
): LlmApi = when (model.apiFormat) {
    ModelApiFormat.CHAT_COMPLETIONS -> ChatCompletionsApi(model, transport, json)
    ModelApiFormat.RESPONSES -> ResponsesApi(model, transport, json)
    ModelApiFormat.ANTHROPIC_MESSAGES -> AnthropicMessagesApi(model, transport, json)
}
