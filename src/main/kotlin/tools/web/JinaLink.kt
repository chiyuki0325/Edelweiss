package ink.chyk.edelweiss.tools.web

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable

/** Jina Reader 服务端的页面加载预算（秒）。 */
private const val JINA_PAGE_TIMEOUT_SECONDS = 15

@Serializable
private data class JinaResponse(
    val code: Int = 0,
    val name: String? = null,
    val message: String? = null,
    val data: JinaData? = null,
)

@Serializable
private data class JinaData(
    val title: String? = null,
    val content: String? = null,
)

/**
 * 责任链的最后一环：通过 Jina Reader（https://r.jina.ai）把页面转成 markdown。
 *
 * `X-Engine: auto` 让 Jina 自己决定要不要退回无头浏览器渲染 JS 页面，模型不需要选引擎；
 * 缓存和链接、图片的保留都沿用 Jina 的默认策略，模型可以顺着正文里的链接继续抓取。
 * 带上 API key 才有更高的限流额度，留空则匿名调用。
 */
class JinaLink(
    private val apiKey: String,
    private val httpClient: HttpClient,
) : WebFetchLink {
    override suspend fun fetch(url: String): WebFetchStep {
        val response = httpClient.get("https://r.jina.ai/$url") {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            header("X-Engine", "auto")
            header("X-Timeout", JINA_PAGE_TIMEOUT_SECONDS.toString())
            if (apiKey.isNotBlank()) {
                header(HttpHeaders.Authorization, "Bearer $apiKey")
            }
        }
        if (!response.status.isSuccess()) {
            error("Jina Reader returned HTTP ${response.status.value}: ${redactUpstreamError(response.bodyAsText())}")
        }
        val body = response.body<JinaResponse>()
        val data = body.data
        if (body.code != 200 || data == null) {
            error("Jina Reader failed (${body.code}): ${body.message ?: body.name ?: "no detail"}")
        }
        return WebFetchStep.Done(WebFetchResult(title = data.title, content = data.content.orEmpty()))
    }
}
