package ink.chyk.edelweiss.adapter.onebot.persistence

import ink.chyk.edelweiss.database.NANOS_PER_SECOND
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Clock
import kotlin.time.Instant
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

/** 保存尚未完成转换的OneBot原始事件，重启后仍能补齐成员信息和合并转发内容。 */
class OneBotInboxRepository(
    private val database: Database,
) {
    data class Pending(
        val id: Long,
        val raw: JsonObject,
        val receivedAt: Instant,
        val failures: Int,
        val retryAtNs: Long,
    )

    suspend fun append(chatId: String, raw: JsonObject, receivedAt: Instant): Long =
        withContext(Dispatchers.IO) {
            transaction(database) {
                OneBotInboxTable.insert {
                    it[OneBotInboxTable.chatId] = chatId
                    it[OneBotInboxTable.raw] = raw.toString()
                    it[receivedAtNs] = receivedAt.toEpochNanos()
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
                    instantFromEpochNanos(it[OneBotInboxTable.receivedAtNs]),
                    it[OneBotInboxTable.failures],
                    it[OneBotInboxTable.retryAtNs],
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
                it[retryAtNs] = Clock.System.now().toEpochNanos() + 60L * NANOS_PER_SECOND
                it[lastError] = error.javaClass.simpleName
            }
        }
    }

    /** 在写入聊天投影的事务内移除原始事件，交接失败时两边一起回滚。 */
    fun deleteInTransaction(id: Long) {
        check(OneBotInboxTable.deleteWhere { OneBotInboxTable.id eq id } == 1)
    }

    suspend fun discard(id: Long) = withContext(Dispatchers.IO) {
        transaction(database) { OneBotInboxTable.deleteWhere { OneBotInboxTable.id eq id } }
    }
}
