package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import io.ktor.client.*
import io.ktor.client.engine.java.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * LLM 的共享基础设施。
 *
 * 协议实现由 [LlmBeanRegistrar] 按 `models` 配置项创建，这里只提供所有模型共用的 JSON、HTTP 客户端和 SSE 传输。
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
}
