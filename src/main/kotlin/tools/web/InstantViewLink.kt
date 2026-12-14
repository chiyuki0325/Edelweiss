package ink.chyk.edelweiss.tools.web

import ink.chyk.edelweiss.adapter.InstantViewAdapter

/**
 * 责任链的中间一环：Telegram 有这个地址的 Instant View 就直接用，没有就交给下一环。
 *
 * 抓取走 UserBot 的 `messages.getWebPage`，失败时抛异常，由工具记日志后交给下一环。
 */
class InstantViewLink(private val adapter: InstantViewAdapter) : WebFetchLink {
    override suspend fun fetch(url: String): WebFetchStep {
        val page = adapter.fetchInstantView(url) ?: return WebFetchStep.Next(url)
        return WebFetchStep.Done(WebFetchResult(title = page.title, content = page.content))
    }
}
