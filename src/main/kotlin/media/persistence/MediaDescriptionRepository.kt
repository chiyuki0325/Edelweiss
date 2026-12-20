package ink.chyk.edelweiss.media.persistence

import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * 媒体描述永久表的 DB 访问层。
 *
 * 只按「带前缀的描述主键 + 详尽度」做单表读写与批量查询，前缀约定由媒体层负责。
 */
class MediaDescriptionRepository(
    private val database: Database,
) {
    data class StoredMediaDescription(
        val id: String,
        val detail: String,
        val altText: String,
        val stickerSetName: String?,
        val updatedAtNs: Long,
    )

    /** 按主键与详尽度读取单条描述；不存在时返回 null。 */
    suspend fun get(id: String, detail: String = LOW): StoredMediaDescription? = withContext(Dispatchers.IO) {
        transaction(database) {
            MediaDescriptionsTable.selectAll()
                .where { (MediaDescriptionsTable.id eq id) and (MediaDescriptionsTable.detail eq detail) }
                .singleOrNull()
                ?.toStored()
        }
    }

    /** 批量按主键读取 `low` 描述，用于 Custom Emoji 入站前预查询以跳过平台下载。 */
    suspend fun getAll(ids: Collection<String>): Map<String, StoredMediaDescription> {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return emptyMap()
        return withContext(Dispatchers.IO) {
            transaction(database) {
                val result = LinkedHashMap<String, StoredMediaDescription>(distinctIds.size)
                for (chunk in distinctIds.chunked(500)) {
                    MediaDescriptionsTable.selectAll()
                        .where { (MediaDescriptionsTable.id inList chunk) and (MediaDescriptionsTable.detail eq LOW) }
                        .forEach { row ->
                            val stored = row.toStored()
                            result[stored.id] = stored
                        }
                }
                result
            }
        }
    }

    /** 写入或更新一条描述记录。 */
    suspend fun upsert(
        id: String,
        altText: String,
        stickerSetName: String?,
        updatedAtNs: Long,
        detail: String = LOW,
    ) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                MediaDescriptionsTable.insertIgnore {
                    it[MediaDescriptionsTable.id] = id
                    it[MediaDescriptionsTable.detail] = detail
                    it[MediaDescriptionsTable.altText] = altText
                    it[MediaDescriptionsTable.stickerSetName] = stickerSetName
                    it[MediaDescriptionsTable.updatedAtNs] = updatedAtNs
                }
                MediaDescriptionsTable.update({
                    (MediaDescriptionsTable.id eq id) and (MediaDescriptionsTable.detail eq detail)
                }) {
                    it[MediaDescriptionsTable.altText] = altText
                    if (stickerSetName != null) {
                        it[MediaDescriptionsTable.stickerSetName] = stickerSetName
                    }
                    it[MediaDescriptionsTable.updatedAtNs] = updatedAtNs
                }
            }
        }
    }

    private fun ResultRow.toStored(): StoredMediaDescription = StoredMediaDescription(
        id = this[MediaDescriptionsTable.id],
        detail = this[MediaDescriptionsTable.detail],
        altText = this[MediaDescriptionsTable.altText],
        stickerSetName = this[MediaDescriptionsTable.stickerSetName],
        updatedAtNs = this[MediaDescriptionsTable.updatedAtNs],
    )

    companion object {
        const val LOW = "low"
        const val HIGH = "high"
    }
}
