package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 媒体转文字描述的永久缓存表。
 *
 * 与 `media_cache` 彻底解耦，不受原文件 TTL 清理影响。主键 `id` 按媒体类型加前缀区分：
 * - `img_<sha256>`：普通静图（仅 `LOW` 细节读写）
 * - `sticker_<sha256>`：静态贴纸
 * - `animation_<sha256>`：动图、视频与动态贴纸
 * - `emoji_<customEmojiId>`：Telegram Custom Emoji
 */
object MediaDescriptionsTable : Table("media_descriptions") {
    val id = text("id")
    val altText = text("alt_text")
    val stickerSetName = text("sticker_set_name").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}
