package ink.chyk.edelweiss.tools.web

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val TAVILY_SEARCH_ENDPOINT = "https://api.tavily.com/search"
private const val TAVILY_MAX_RESULTS = 5

@Serializable
private data class TavilySearchRequest(
    @SerialName("api_key")
    val apiKey: String,
    val query: String,
    @SerialName("search_depth")
    val searchDepth: String,
    @SerialName("include_answer")
    val includeAnswer: Boolean,
    @SerialName("max_results")
    val maxResults: Int,
)

@Serializable
private data class TavilySearchResponse(
    val answer: String? = null,
    val results: List<TavilyResult> = emptyList(),
)

@Serializable
private data class TavilyResult(
    val title: String = "",
    val url: String = "",
    val content: String = "",
)

/**
 * Tavily 搜索后端。
 *
 * 固定使用 basic 深度并让 Tavily 生成综述，结果取 5 条；模型要读某条结果的全文，再用 web_fetch 抓取。
 */
class TavilySearchProvider(
    private val apiKey: String,
    private val httpClient: HttpClient,
) : WebSearchProvider {
    override suspend fun search(query: String): WebSearchResponse {
        val response = httpClient.post(TAVILY_SEARCH_ENDPOINT) {
            contentType(ContentType.Application.Json)
            setBody(
                TavilySearchRequest(
                    apiKey = apiKey,
                    query = query,
                    searchDepth = "basic",
                    includeAnswer = true,
                    maxResults = TAVILY_MAX_RESULTS,
                ),
            )
        }
        if (!response.status.isSuccess()) {
            error("Tavily API returned HTTP ${response.status.value}: ${redactUpstreamError(response.bodyAsText())}")
        }
        val body = response.body<TavilySearchResponse>()
        return WebSearchResponse(
            answer = body.answer,
            results = body.results.map { hit ->
                WebSearchHit(title = hit.title, url = hit.url, snippet = hit.content)
            },
        )
    }
}
