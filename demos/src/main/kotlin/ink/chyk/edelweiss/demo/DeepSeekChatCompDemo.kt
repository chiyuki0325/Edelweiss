package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.chatcomp.ChatCompletionsApi
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    llmHttpClient().use { httpClient ->
        val model = ModelConfig(
            apiBaseUrl = "https://api.deepseek.com/v1",
            apiKey = readDeepSeekToken(),
            model = "deepseek-flash",
            apiFormat = ModelApiFormat.CHAT_COMPLETIONS,
        )
        val api = ChatCompletionsApi(
            model = model,
            transport = SseHttpTransport(httpClient),
            json = LlmJson,
        )
        runWeatherToolDemo(api)
    }
}
