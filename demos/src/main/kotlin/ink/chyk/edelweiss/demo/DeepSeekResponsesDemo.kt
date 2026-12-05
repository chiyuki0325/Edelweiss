package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.LlmConfiguration
import ink.chyk.edelweiss.llm.responses.ResponsesApi
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.springframework.context.annotation.AnnotationConfigApplicationContext

fun main() = runBlocking {
    AnnotationConfigApplicationContext(LlmConfiguration::class.java).use { context ->
        val model = ModelConfig(
            apiBaseUrl = "https://api.deepseek.com/v1",
            apiKey = readDeepSeekToken(),
            model = "deepseek-flash",
            apiFormat = ModelApiFormat.RESPONSES,
        )
        val api = ResponsesApi(
            model,
            context.getBean(SseHttpTransport::class.java),
            context.getBean(Json::class.java),
        )
        runWeatherToolDemo(api)
    }
}
