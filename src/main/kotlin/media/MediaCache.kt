package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.database.repos.MediaCacheRepository
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * 全局媒体原文件缓存。
 * OneBot 等平台的媒体 id / 媒体链接很容易过期，无法长期存取；所以在入站时把媒体字节存到本地数据库里。
 *
 * 以媒体字节的 SHA-256 为键，同一份原文件在 `media_cache` 里只存一行。
 * 入站流程、`ask_about_image` 与 `read_image` 共用同一个实例按 [MediaId] 取回原文件。
 *
 * [get] 命中时刷新最近访问时间；[cleanup] 按这个时间删除长期未使用的条目。
 */
class MediaCache(
    private val repository: MediaCacheRepository,
    private val ttl: Duration,
    private val clock: Clock = Clock.System,
) {
    /** 写入字节并返回内容 id；相同内容重复写入只刷新访问时间。 */
    suspend fun put(bytes: ByteArray, mimeType: String? = null): MediaId {
        val id = MediaId(sha256(bytes))
        repository.put(id.value, mimeType, bytes, clock.now().toEpochMilliseconds())
        return id
    }

    /** 按 id 取回字节；命中时刷新最近访问时间，不存在时返回 null。 */
    suspend fun get(id: MediaId): MediaBlob? {
        val stored = repository.get(id.value, clock.now().toEpochMilliseconds()) ?: return null
        return MediaBlob(id, stored.mimeType, stored.bytes)
    }

    /** 按配置的 TTL 清理长期未访问的条目，返回删除行数。 */
    suspend fun cleanup(): Int = cleanup(ttl)

    /** 清理超过 [olderThan] 未被访问的条目，返回删除行数。 */
    suspend fun cleanup(olderThan: Duration): Int {
        val cutoffMs = (clock.now() - olderThan).toEpochMilliseconds()
        return repository.deleteAccessedBefore(cutoffMs)
    }

    companion object {
        /** 后台定时清理的间隔。 */
        val cleanupInterval: Duration = 1.days

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}

/**
 * 媒体缓存的内容寻址 id，为媒体字节的 64 位小写十六进制 SHA-256。
 *
 * 同一个 [MediaId] 永远对应同一份字节，全局跨 chat 唯一。
 */
@JvmInline
value class MediaId(val value: String)

/** 从缓存取回的原始媒体字节。 */
class MediaBlob(
    val id: MediaId,
    val mimeType: String?,
    val bytes: ByteArray,
)
