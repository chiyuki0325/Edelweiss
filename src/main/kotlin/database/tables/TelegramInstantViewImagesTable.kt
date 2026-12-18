package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * Telegram Instant View 图片引用表。
 *
 * `web_fetch` 抓到 Instant View 页面后，把页面里的照片按 `(page_url, photo_id)` 登记成一行，
 * 模型看到的就是自增 `id` 转成的 `image_id`。`media_id` 是第一次下载后原字节在 `media_cache`
 * 的 sha256；缓存按 TTL 清掉字节后，仍可按 `page_url + photo_id` 重新取回。
 */
object TelegramInstantViewImagesTable : Table("telegram_instantview_images") {
    val id = long("id").autoIncrement()
    val pageUrl = text("page_url")
    val photoId = text("photo_id")
    val mediaId = text("media_id").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index("telegram_instantview_images_page_url_photo_id", true, pageUrl, photoId)
    }
}
