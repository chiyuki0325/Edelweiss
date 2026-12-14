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

private const val DEEPSEEK_FETCH_ENDPOINT = "https://api.deepseek.com/v1/tools/fetch"

@Serializable
private data class DeepSeekFetchRequest(
    val url: String,
)

@Serializable
private data class DeepSeekFetchResponse(
    val title: String = "",
    val content: String = "",
)

/**
 * 责任链的最后一环：通过 DeepSeek Fetch API（https://api.deepseek.com/v1/tools/fetch）把页面转成 markdown。
 *
 * 接口直接返回标题和 markdown 正文，标题不可用时是空串。抓不到可用正文时返回 404，按失败处理。
 */
class DeepSeekLink(
    private val apiKey: String,
    private val httpClient: HttpClient,
) : WebFetchLink {
    override suspend fun fetch(url: String): WebFetchStep {
        val response = httpClient.post(DEEPSEEK_FETCH_ENDPOINT) {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            contentType(ContentType.Application.Json)
            setBody(DeepSeekFetchRequest(url = url))
        }
        if (!response.status.isSuccess()) {
            error(
                "DeepSeek Fetch API returned HTTP ${response.status.value}: " +
                    redactUpstreamError(response.bodyAsText()),
            )
        }
        val body = response.body<DeepSeekFetchResponse>()
        return WebFetchStep.Done(
            WebFetchResult(title = body.title.takeIf { it.isNotBlank() }, content = body.content),
        )
    }
}
