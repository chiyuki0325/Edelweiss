package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock
import kotlin.time.Instant

/** 保存尚未完成转换的OneBot原始事件，重启后仍能补齐成员信息和合并转发内容。 */
class OneBotInboxRepository(
    private val database: Database,
    private val events: ChatEventRepository,
) {
    data class Pending(
        val id: Long,
        val raw: JsonObject,
        val receivedAt: Instant,
        val failures: Int,
        val retryAtMs: Long,
    )

    suspend fun append(chatId: String, raw: JsonObject, receivedAt: Instant): Long =
        withContext(Dispatchers.IO) {
            transaction(database) {
                OneBotInboxTable.insert {
                    it[OneBotInboxTable.chatId] = chatId
                    it[OneBotInboxTable.raw] = raw.toString()
                    it[receivedAtMs] = receivedAt.toEpochMilliseconds()
                }[OneBotInboxTable.id]
            }
        }

    /** 队头：按接收顺序最早的一条原始事件，不管它是否到了重试时间。 */
    suspend fun head(chatId: String): Pending? = withContext(Dispatchers.IO) {
        transaction(database) {
            OneBotInboxTable.selectAll().where {
                OneBotInboxTable.chatId eq chatId
            }.orderBy(OneBotInboxTable.id to SortOrder.ASC).limit(1).singleOrNull()?.let {
                Pending(
                    it[OneBotInboxTable.id],
                    Json.parseToJsonElement(it[OneBotInboxTable.raw]).jsonObject,
                    Instant.fromEpochMilliseconds(it[OneBotInboxTable.receivedAtMs]),
                    it[OneBotInboxTable.failures],
                    it[OneBotInboxTable.retryAtMs],
                )
            }
        }
    }

    suspend fun failures(id: Long): Int? = withContext(Dispatchers.IO) {
        transaction(database) {
            OneBotInboxTable.selectAll().where { OneBotInboxTable.id eq id }
                .singleOrNull()?.get(OneBotInboxTable.failures)
        }
    }

    suspend fun defer(item: Pending, error: Exception) = withContext(Dispatchers.IO) {
        transaction(database) {
            OneBotInboxTable.update({ OneBotInboxTable.id eq item.id }) {
                it[failures] = item.failures + 1
                it[retryAtMs] = Clock.System.now().toEpochMilliseconds() + 60_000
                it[lastError] = error.javaClass.simpleName
            }
        }
    }

    /**
     * 将原始事件交接为统一事件。
     *
     * 移除收件箱记录与保存转换结果共用事务，写入失败时仍能从原始数据恢复。
     */
    suspend fun commit(id: Long, event: ChatEvent): StoredChatEvent =
        withContext(Dispatchers.IO) {
            transaction(database) {
                val stored = events.insert(event)
                OneBotInboxTable.deleteWhere { OneBotInboxTable.id eq id }
                stored
            }
        }

    suspend fun discard(id: Long) = withContext(Dispatchers.IO) {
        transaction(database) { OneBotInboxTable.deleteWhere { OneBotInboxTable.id eq id } }
    }
}
