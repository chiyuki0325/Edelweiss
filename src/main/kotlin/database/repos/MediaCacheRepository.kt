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
 * 全局媒体缓存的 DB 访问层。
 *
 * 只做单表读写，不计算内容 hash，也不决定 TTL。调用方已经拿到内容 id，
 * 时间列由调用方传入，便于测试和统一时钟。
 */
class MediaCacheRepository(
    private val database: Database,
) {
    /** 缓存里的一行，不含 id 和访问时间。 */
    data class StoredMedia(
        val mimeType: String?,
        val bytes: ByteArray,
    )

    /** 写入一行；同 id 已存在时只刷新最近访问时间。 */
    suspend fun put(id: String, mimeType: String?, bytes: ByteArray, accessedAtMs: Long) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                MediaCacheTable.insertIgnore {
                    it[MediaCacheTable.id] = id
                    it[MediaCacheTable.mimeType] = mimeType
                    it[MediaCacheTable.bytes] = bytes
                    it[MediaCacheTable.lastAccessedAtMs] = accessedAtMs
                }
                MediaCacheTable.update({ MediaCacheTable.id eq id }) {
                    it[lastAccessedAtMs] = accessedAtMs
                }
            }
        }
    }

    /** 读取一行并刷新最近访问时间；不存在时返回 null。 */
    suspend fun get(id: String, accessedAtMs: Long): StoredMedia? = withContext(Dispatchers.IO) {
        transaction(database) {
            val row = MediaCacheTable.selectAll()
                .where { MediaCacheTable.id eq id }
                .singleOrNull() ?: return@transaction null
            val stored = StoredMedia(
                mimeType = row[MediaCacheTable.mimeType],
                bytes = row[MediaCacheTable.bytes],
            )
            MediaCacheTable.update({ MediaCacheTable.id eq id }) {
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
