package ink.chyk.edelweiss.tools.web

import java.net.URI

private val HOST_SUBSTITUTIONS = mapOf(
    "x.com" to "i.fixupx.com",
    "www.x.com" to "i.fixupx.com",
    "twitter.com" to "i.fxtwitter.com",
    "www.twitter.com" to "i.fxtwitter.com",
)

/**
 * 把 X / Twitter 的地址换成 fixupx / fxtwitter 的镜像域名，再交给下一环。
 *
 * 地址解析失败时抛异常，由工具记日志后交给下一环。
 */
class HostSubstitutionLink : WebFetchLink {
    override suspend fun fetch(url: String): WebFetchStep {
        val uri = URI(url)
        val replacement = HOST_SUBSTITUTIONS[uri.host?.lowercase()] ?: return WebFetchStep.Next(url)
        return WebFetchStep.Next(
            URI(uri.scheme, uri.userInfo, replacement, uri.port, uri.path, uri.query, uri.fragment).toString(),
        )
    }
}
