package ink.chyk.edelweiss.tools.web

import ink.chyk.edelweiss.adapter.InstantViewAdapter
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository

/**
 * 责任链的中间一环：Telegram 有这个地址的 Instant View 就直接用，没有就交给下一环。
 *
 * 抓取走 UserBot 的 `messages.getWebPage`，失败时抛异常，由工具记日志后交给下一环。
 * 页面里的照片先登记进引用表，再把桥接端给的临时 token 换成模型可见的 `image-id`。
 */
class InstantViewLink(
    private val adapter: InstantViewAdapter,
    private val images: TelegramInstantViewImageRepository,
) : WebFetchLink {
    override suspend fun fetch(url: String): WebFetchStep {
        val page = adapter.fetchInstantView(url) ?: return WebFetchStep.Next(url)
        var content = page.content
        for (photo in page.photos) {
            val image = images.getOrCreate(pageUrl = url, photoId = photo.photoId)
            content = content.replace(photo.token, "image-id:${image.id}")
        }
        if (page.photos.isNotEmpty()) {
            content = "$IMAGE_ID_NOTE\n\n$content"
        }
        return WebFetchStep.Done(WebFetchResult(title = page.title, content = content))
    }

    private companion object {
        const val IMAGE_ID_NOTE =
            "Images in this page are marked as <image-id:N> (use the number N as image_id)."
    }
}
