package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.anthropic.AnthropicMessagesApi
import ink.chyk.edelweiss.llm.chat.ChatCompletionsApi
import ink.chyk.edelweiss.llm.responses.ResponsesApi
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.serialization.json.Json
import org.springframework.beans.factory.BeanRegistrar
import org.springframework.beans.factory.BeanRegistry
import org.springframework.core.env.Environment

/**
 * 按 `models` 配置项注册具名的 [LlmApi] Bean。
 *
 * Bean 名是 `llmApi:<模型名>`，AgentLoop 等在创建时按 chat 配置里的模型名取对应实例。
 * 每个配置项一个实例，实例内部各自限流；同一个配置项被多个 chat 使用时复用同一个实例。
 */
class LlmBeanRegistrar(
    private val config: AppConfig,
) : BeanRegistrar {
    override fun register(registry: BeanRegistry, env: Environment) {
        for ((chatId, chat) in config.chats) {
            require(chat.model in config.models) {
                "chat '$chatId' references unknown model '${chat.model}'"
            }
        }
        for ((name, model) in config.models) {
            registry.registerBean("llmApi:$name", LlmApi::class.java) { spec ->
                spec.supplier { context ->
                    createLlmApi(
                        model = model,
                        transport = context.bean(SseHttpTransport::class.java),
                        json = context.bean(Json::class.java),
                    )
                }
            }
        }
    }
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
