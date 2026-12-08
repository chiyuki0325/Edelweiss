package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.searchableText
import ink.chyk.edelweiss.database.messageIdOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Instant

class ChatEventRepository(
    private val database: Database,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun append(event: ChatEvent): Long = withContext(Dispatchers.IO) {
        transaction(database) { insert(event) }
    }

    /** 由持有当前事务的仓库调用，使入站任务与转换结果能够在同一事务中交接。 */
    internal fun insert(event: ChatEvent): Long =
        ChatEventsTable.insert {
            it[chatId] = event.chatId
            it[messageId] = event.payload.messageIdOrNull()
            it[receivedAtMs] = event.receivedAt.toEpochMilliseconds()
            it[occurredAtMs] = event.occurredAt.toEpochMilliseconds()
            it[text] = event.payload.searchableText()
            it[payload] = json.encodeToString<ChatEventPayload>(event.payload)
        }[ChatEventsTable.id]

    suspend fun load(
        chatId: String,
        since: Instant? = null,
    ): List<ChatEvent> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            val query = ChatEventsTable.selectAll()
                .where { ChatEventsTable.chatId eq chatId }
            if (since != null) {
                query.andWhere { ChatEventsTable.receivedAtMs greaterEq since.toEpochMilliseconds() }
            }
            query.orderBy(
                ChatEventsTable.receivedAtMs to SortOrder.ASC,
                ChatEventsTable.id to SortOrder.ASC,
            ).toList()
        }
        rows.map { row ->
            ChatEvent(
                chatId = row[ChatEventsTable.chatId],
                receivedAt = Instant.fromEpochMilliseconds(row[ChatEventsTable.receivedAtMs]),
                occurredAt = Instant.fromEpochMilliseconds(row[ChatEventsTable.occurredAtMs]),
                payload = json.decodeFromString<ChatEventPayload>(row[ChatEventsTable.payload]),
            )
        }
    }

    /** 按自增 ID 游标加载之后的事件，避免冷启动或压缩后全量回放历史。 */
    suspend fun loadAfter(
        chatId: String,
        afterEventId: Long = 0L,
    ): List<StoredChatEvent> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            val query = ChatEventsTable.selectAll()
                .where { ChatEventsTable.chatId eq chatId }
            if (afterEventId > 0L) {
                query.andWhere { ChatEventsTable.id greater afterEventId }
            }
            query.orderBy(
                ChatEventsTable.receivedAtMs to SortOrder.ASC,
                ChatEventsTable.id to SortOrder.ASC,
            ).toList()
        }
        rows.map { row ->
            StoredChatEvent(
                id = row[ChatEventsTable.id],
                event = ChatEvent(
                    chatId = row[ChatEventsTable.chatId],
                    receivedAt = Instant.fromEpochMilliseconds(row[ChatEventsTable.receivedAtMs]),
                    occurredAt = Instant.fromEpochMilliseconds(row[ChatEventsTable.occurredAtMs]),
                    payload = json.decodeFromString<ChatEventPayload>(row[ChatEventsTable.payload]),
                ),
            )
        }
    }

    /** 按 `(chat_id, message_id)` 索引查询指定消息是否为当前账号自身发出，用于压缩后仍能识别回复自己的老消息。 */
    suspend fun isMessageFromMyself(
        chatId: String,
        messageId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val payloads = transaction(database) {
            ChatEventsTable.selectAll()
                .where {
                    (ChatEventsTable.chatId eq chatId) and
                        (ChatEventsTable.messageId eq messageId)
                }
                .map { it[ChatEventsTable.payload] }
        }
        payloads.any { raw ->
            val decoded = json.decodeFromString<ChatEventPayload>(raw)
            decoded is ChatEventPayload.Message && decoded.isMyself
        }
    }
}
