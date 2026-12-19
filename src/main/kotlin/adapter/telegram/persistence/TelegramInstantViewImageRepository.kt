package ink.chyk.edelweiss.adapter.telegram.persistence

import ink.chyk.edelweiss.database.tables.TelegramInstantViewImagesTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * Telegram Instant View 图片引用表的 DB 访问层。
 *
 * 同一个 `(page_url, photo_id)` 只登记一次，重复抓同一页复用同一个 `image_id`。
 */
class TelegramInstantViewImageRepository(
    private val database: Database,
) {
    data class StoredInstantViewImage(
        val id: Long,
        val pageUrl: String,
        val photoId: String,
        val mediaId: String?,
    )

    suspend fun get(id: Long): StoredInstantViewImage? = withContext(Dispatchers.IO) {
        transaction(database) {
            TelegramInstantViewImagesTable.selectAll()
                .where { TelegramInstantViewImagesTable.id eq id }
                .singleOrNull()
                ?.toStored()
        }
    }

    suspend fun getOrCreate(pageUrl: String, photoId: String): StoredInstantViewImage = withContext(Dispatchers.IO) {
        transaction(database) {
            TelegramInstantViewImagesTable.insertIgnore {
                it[TelegramInstantViewImagesTable.pageUrl] = pageUrl
                it[TelegramInstantViewImagesTable.photoId] = photoId
            }
            TelegramInstantViewImagesTable.selectAll()
                .where {
                    (TelegramInstantViewImagesTable.pageUrl eq pageUrl) and
                        (TelegramInstantViewImagesTable.photoId eq photoId)
                }
                .single()
                .toStored()
        }
    }

    suspend fun setMediaId(id: Long, mediaId: String) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                TelegramInstantViewImagesTable.update({ TelegramInstantViewImagesTable.id eq id }) {
                    it[TelegramInstantViewImagesTable.mediaId] = mediaId
                }
            }
        }
    }

    private fun ResultRow.toStored(): StoredInstantViewImage = StoredInstantViewImage(
        id = this[TelegramInstantViewImagesTable.id],
        pageUrl = this[TelegramInstantViewImagesTable.pageUrl],
        photoId = this[TelegramInstantViewImagesTable.photoId],
        mediaId = this[TelegramInstantViewImagesTable.mediaId],
    )
}
