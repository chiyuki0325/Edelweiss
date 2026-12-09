package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.database.tables.MediaCacheTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * 全局媒体原文件缓存的 DB 访问层。
 *
 * 调用方传入已经算好的 SHA-256 和时间戳，仓库只负责单表读写与按时间清理。
 */
class MediaCacheRepository(
    private val database: Database,
) {
    /** 缓存里的一行原文件数据。 */
    data class StoredMedia(
        val mimeType: String?,
        val bytes: ByteArray,
    )

    /** 写入一行；相同 `sha256` 已存在时只刷新最近访问时间。 */
    suspend fun put(sha256: String, mimeType: String?, bytes: ByteArray, accessedAtMs: Long) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                MediaCacheTable.insertIgnore {
                    it[MediaCacheTable.sha256] = sha256
                    it[MediaCacheTable.mimeType] = mimeType
                    it[MediaCacheTable.bytes] = bytes
                    it[MediaCacheTable.lastAccessedAtMs] = accessedAtMs
                }
                MediaCacheTable.update({ MediaCacheTable.sha256 eq sha256 }) {
                    it[lastAccessedAtMs] = accessedAtMs
                }
            }
        }
    }

    /** 读取一行并刷新最近访问时间；不存在时返回 null。 */
    suspend fun get(sha256: String, accessedAtMs: Long): StoredMedia? = withContext(Dispatchers.IO) {
        transaction(database) {
            val row = MediaCacheTable.selectAll()
                .where { MediaCacheTable.sha256 eq sha256 }
                .singleOrNull() ?: return@transaction null
            val stored = StoredMedia(
                mimeType = row[MediaCacheTable.mimeType],
                bytes = row[MediaCacheTable.bytes],
            )
            MediaCacheTable.update({ MediaCacheTable.sha256 eq sha256 }) {
                it[lastAccessedAtMs] = accessedAtMs
            }
            stored
        }
    }

    /** 删除最近访问时间早于 [cutoffMs] 的行，返回删除行数。 */
    suspend fun deleteAccessedBefore(cutoffMs: Long): Int = withContext(Dispatchers.IO) {
        transaction(database) {
            MediaCacheTable.deleteWhere { MediaCacheTable.lastAccessedAtMs less cutoffMs }
        }
    }
}
