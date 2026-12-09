package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.*
import io.ktor.client.engine.java.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * LLM 的共享基础设施与 [LlmRegistry] 装配。
 *
 * 这里提供共用的 JSON、HTTP 客户端、SSE 传输，并按 `models` 配置项构建单例 [LlmRegistry]，
 * 启动时校验每个 chat 引用的模型名是否存在。
 */
@Configuration(proxyBeanMethods = false)
class LlmConfiguration {
    @Bean
    fun llmJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Bean(destroyMethod = "close")
    fun llmHttpClient(
        llmJson: Json,
    ): HttpClient = HttpClient(Java) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(llmJson)
        }
    }

    @Bean
    fun sseHttpTransport(
        llmHttpClient: HttpClient,
    ): SseHttpTransport = SseHttpTransport(llmHttpClient)

    @Bean
    fun systemOneClient(
        config: AppConfig,
        llmHttpClient: HttpClient,
        llmJson: Json,
    ): SystemOneClient? = config.systemOne?.let { systemOneConfig ->
        SystemOneClient(
            config = systemOneConfig,
            httpClient = llmHttpClient,
            json = llmJson,
        )
    }

    @Bean
    fun llmRegistry(
        config: AppConfig,
        transport: SseHttpTransport,
        json: Json,
    ): LlmRegistry {
        for ((chatId, chat) in config.chats) {
            require(chat.model in config.models) {
                "chat '$chatId' references unknown model '${chat.model}'"
            }
            chat.imageToText?.let { imageToText ->
                require(imageToText.model in config.models) {
                    "chat '$chatId' imageToText references unknown model '${imageToText.model}'"
                }
            }
            chat.animationToText?.let { animationToText ->
                require(animationToText.model in config.models) {
                    "chat '$chatId' animationToText references unknown model '${animationToText.model}'"
                }
            }
            chat.customEmojiToText?.let { customEmojiToText ->
                require(customEmojiToText.model in config.models) {
                    "chat '$chatId' customEmojiToText references unknown model '${customEmojiToText.model}'"
                }
            }
            chat.compaction.model?.let { compactionModel ->
                require(compactionModel in config.models) {
                    "chat '$chatId' compaction references unknown model '$compactionModel'"
                }
            }
        }
        val apis = config.models.mapValues { (_, model) ->
            createLlmApi(model = model, transport = transport, json = json)
        }
        return LlmRegistry(apis)
    }
}
