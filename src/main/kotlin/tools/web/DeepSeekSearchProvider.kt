package ink.chyk.edelweiss.tools.web

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable

private const val DEEPSEEK_SEARCH_ENDPOINT = "https://api.deepseek.com/v1/tools/search"
private const val DEEPSEEK_MAX_RESULTS = 5

@Serializable
private data class DeepSeekSearchRequest(
    val query: String,
    val count: Int,
)

@Serializable
private data class DeepSeekSearchResponse(
    val results: List<DeepSeekSearchResult> = emptyList(),
)

@Serializable
private data class DeepSeekSearchResult(
    val title: String = "",
    val url: String = "",
    val snippet: String = "",
)

/**
 * DeepSeek 搜索后端，走独立的 Search API（https://api.deepseek.com/v1/tools/search）。
 *
 * 这个接口只返回结果列表，没有生成式综述，所以 [WebSearchResponse.answer] 恒为 null。
 * 每条结果取 `snippet`；另一个摘要字段 `summary` 实测单条常有几千字（文档写的是 600 到 800 字），
 * 5 条就会超过工具输出上限。
 * 接口按次计费，`count` 不影响价格，这里和 Tavily 一样取 5 条。
 */
class DeepSeekSearchProvider(
    private val apiKey: String,
    private val httpClient: HttpClient,
) : WebSearchProvider {
    override suspend fun search(query: String): WebSearchResponse {
        val response = httpClient.post(DEEPSEEK_SEARCH_ENDPOINT) {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            contentType(ContentType.Application.Json)
            setBody(DeepSeekSearchRequest(query = query, count = DEEPSEEK_MAX_RESULTS))
        }
        if (!response.status.isSuccess()) {
            error(
                "DeepSeek Search API returned HTTP ${response.status.value}: " +
                    redactUpstreamError(response.bodyAsText()),
            )
        }
        val body = response.body<DeepSeekSearchResponse>()
        return WebSearchResponse(
            answer = null,
            results = body.results.map { hit ->
                WebSearchHit(title = hit.title, url = hit.url, snippet = hit.snippet)
            },
        )
    }
}
