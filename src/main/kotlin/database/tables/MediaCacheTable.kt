package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 全局媒体原文件缓存表。
 *
 * 主键 `sha256` 是媒体字节的 64 位小写十六进制 SHA-256，同一份字节只存一行。
 * `last_accessed_at_ms` 既在读取命中时刷新，也用于按 TTL 定期清理。
 */
object MediaCacheTable : Table("media_cache") {
    val sha256 = text("sha256")
    val mimeType = text("mime_type").nullable()
    val bytes = binary("bytes")
    val lastAccessedAtMs = long("last_accessed_at_ms")

    override val primaryKey = PrimaryKey(sha256)

    init {
        index(false, lastAccessedAtMs)
    }
}
