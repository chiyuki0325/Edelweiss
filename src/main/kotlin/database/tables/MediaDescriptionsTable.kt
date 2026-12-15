package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 媒体转文字描述的永久缓存表。
 *
 * 与 `media_cache` 彻底解耦，不受原文件 TTL 清理影响。主键 `id` 按媒体类型加前缀区分：
 * - `img_<sha256>`：普通静图
 * - `sticker_<sha256>`：静态贴纸
 * - `animation_<sha256>`：动图与动态贴纸
 * - `emoji_<customEmojiId>`：Telegram Custom Emoji
 *
 * 同一个 `id` 可以有多行，按 [detail] 区分详略：`low` 是入站渲染用的简明描述，`high` 是精读结果，
 * 两者互不覆盖。只有静图会同时存在两行，其它媒体只有 `low` 一行。
 */
object MediaDescriptionsTable : Table("media_descriptions") {
    val id = text("id")
    val detail = text("detail")
    val altText = text("alt_text")
    val stickerSetName = text("sticker_set_name").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id, detail)
}
