package ink.chyk.edelweiss.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * 全局媒体原文件缓存。
 * OneBot 等平台的媒体 id / 媒体链接很容易过期，无法长期存取；所以在入站时把媒体字节落盘到本地目录。
 *
 * 以媒体字节的 SHA-256 为键，按前两位分桶存为 `<rootDir>/<sha256[0..1]>/<sha256>`，同一份字节只存一个文件。
 * 入站流程、`download_attachment`、`ask_about_image` 与 `read_image` 共用同一个实例按 [MediaId] 取回原文件。
 *
 * 内容按哈希不可变，文件 `mtime` 专门用来记录最近访问时间：[put] 和 [get] 命中时刷新它，[cleanup] 按它删除长期未使用的文件。
 */
class MediaCache(
    private val rootDir: Path,
    private val ttl: Duration,
    private val clock: Clock = Clock.System,
) {
    /** 写入字节并返回内容 id；相同内容已存在时只刷新最近访问时间。 */
    suspend fun put(bytes: ByteArray): MediaId {
        val hash = sha256(bytes)
        val nowMs = clock.now().toEpochMilliseconds()
        withContext(Dispatchers.IO) {
            writeEntry(rootDir, hash, bytes, nowMs)
        }
        return MediaId(hash)
    }

    /** 按 id 取回字节；命中时刷新最近访问时间，不存在时返回 null。 */
    suspend fun get(id: MediaId): ByteArray? {
        if (!isValidSha256(id.value)) return null
        return withContext(Dispatchers.IO) {
            val target = entryPath(rootDir, id.value)
            val bytes = try {
                Files.readAllBytes(target)
            } catch (_: NoSuchFileException) {
                return@withContext null
            }
            // 读取已拿到字节，即使并发清理恰好删掉文件也不影响本次命中。
            try {
                Files.setLastModifiedTime(target, FileTime.fromMillis(clock.now().toEpochMilliseconds()))
            } catch (_: NoSuchFileException) {
            }
            bytes
        }
    }

    /** 按配置的 TTL 清理长期未访问的文件，返回删除数量。 */
    suspend fun cleanup(): Int = cleanup(ttl)

    /** 清理超过 [olderThan] 未被访问的文件，返回删除数量。 */
    suspend fun cleanup(olderThan: Duration): Int = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(rootDir)) return@withContext 0
        val nowMs = clock.now().toEpochMilliseconds()
        val cutoffMs = nowMs - olderThan.inWholeMilliseconds
        val staleTempCutoffMs = nowMs - STALE_TEMP_AGE.inWholeMilliseconds
        var removed = 0

        Files.list(rootDir).use { buckets ->
            for (bucket in buckets) {
                val bucketName = bucket.fileName?.toString() ?: continue
                if (!isBucketName(bucketName) || !Files.isDirectory(bucket)) continue
                Files.list(bucket).use { entries ->
                    for (entry in entries) {
                        val name = entry.fileName?.toString() ?: continue
                        val mtimeMs = try {
                            Files.getLastModifiedTime(entry).toMillis()
                        } catch (_: NoSuchFileException) {
                            continue
                        }
                        when {
                            isValidSha256(name) && mtimeMs < cutoffMs -> {
                                if (Files.deleteIfExists(entry)) removed++
                            }

                            isTempFileName(name) && mtimeMs < staleTempCutoffMs -> {
                                Files.deleteIfExists(entry)
                            }
                        }
                    }
                }
            }
        }
        removed
    }

    companion object {
        /** 后台定时清理的间隔。 */
        val cleanupInterval: Duration = 1.days

        /** 进程异常中断遗留的临时文件超过这个时间后由清理顺手回收。 */
        private val STALE_TEMP_AGE: Duration = 1.hours

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        internal fun isValidSha256(value: String): Boolean =
            value.length == 64 && value.all(::isLowerHex)

        internal fun entryPath(rootDir: Path, sha256: String): Path =
            rootDir.resolve(sha256.substring(0, 2)).resolve(sha256)

        /**
         * 将一份已知哈希的媒体字节原子落盘，并把文件 `mtime` 设为 [accessedAtMs]。
         *
         * 供日常写入和旧库 `media_cache` 表迁出复用，保证目录布局、原子写入与时间戳语义一致。
         */
        internal fun writeEntry(rootDir: Path, sha256: String, bytes: ByteArray, accessedAtMs: Long) {
            require(isValidSha256(sha256)) { "Invalid sha256: $sha256" }
            val target = entryPath(rootDir, sha256)
            val mtime = FileTime.fromMillis(accessedAtMs)

            if (Files.exists(target)) {
                try {
                    Files.setLastModifiedTime(target, mtime)
                    return
                } catch (_: NoSuchFileException) {
                    // 并发清理刚好移除了目标文件，继续走完整写入。
                }
            }

            val parent = target.parent
            Files.createDirectories(parent)
            val temp = parent.resolve(".$sha256.${UUID.randomUUID()}.tmp")
            try {
                Files.write(temp, bytes)
                Files.setLastModifiedTime(temp, mtime)
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (error: Throwable) {
                runCatching { Files.deleteIfExists(temp) }
                throw error
            }
        }

        private fun isBucketName(name: String): Boolean =
            name.length == 2 && name.all(::isLowerHex)

        private fun isTempFileName(name: String): Boolean =
            name.startsWith(".") && name.endsWith(".tmp")

        private fun isLowerHex(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f'
    }
}

/**
 * 媒体缓存的内容寻址 id，为媒体字节的 64 位小写十六进制 SHA-256。
 *
 * 同一个 [MediaId] 永远对应同一份字节，全局跨 chat 唯一。
 */
@JvmInline
value class MediaId(val value: String)
