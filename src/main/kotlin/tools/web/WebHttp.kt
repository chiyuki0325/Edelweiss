package ink.chyk.edelweiss.tools.web

import ink.chyk.edelweiss.util.outboundHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import java.net.Proxy
import kotlinx.serialization.json.Json

/** 第三方 Web API 响应共用的 JSON 编解码器，上游新增字段不会让解析失败。 */
val WebJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

/**
 * 构造 web_search / web_fetch 使用的 Ktor [HttpClient]，由调用方负责关闭。
 *
 * 请求总时长由各工具自己的 `withTimeoutOrNull` 决定。
 */
fun webHttpClient(
    json: Json = WebJson,
    proxy: Proxy? = null,
): HttpClient = outboundHttpClient(proxy) {
    expectSuccess = false
    install(ContentNegotiation) {
        json(json)
    }
}

/**
 * 上游报错原文交给模型之前，删掉已知的两个不该给模型看的片段：打码的 key 片段和 request_id。
 * 其余内容原样保留。
 */
internal fun redactUpstreamError(body: String): String = body
    .replace(Regex("""\s*\(request_id: [^)]*\)"""), "")
    .replace(Regex("""(?i)(api key: )\S+"""), "$1***")
