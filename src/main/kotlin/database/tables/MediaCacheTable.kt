package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 全局媒体缓存表。
 *
 * 主键是内容寻址 id（`img_` + SHA-256），同一份字节只存一行。
 * `last_accessed_at_ms` 既用于命中时刷新，也用于按时间清理。
 */
object MediaCacheTable : Table("media_cache") {
    val id = text("id")
    val mimeType = text("mime_type").nullable()
    val bytes = binary("bytes")
    val lastAccessedAtMs = long("last_accessed_at_ms")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, lastAccessedAtMs)
    }
}
