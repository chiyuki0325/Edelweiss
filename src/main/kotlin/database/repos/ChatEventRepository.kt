package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.searchableText
import ink.chyk.edelweiss.database.messageIdOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Instant

class ChatEventRepository(
    private val database: Database,
    private val sequences: SequenceRepository = SequenceRepository(database),
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun append(event: ChatEvent): StoredChatEvent = withContext(Dispatchers.IO) {
        transaction(database) { insert(event) }
    }

    /** 由持有当前事务的仓库调用，使入站任务与转换结果能够在同一事务中交接。 */
    internal fun insert(event: ChatEvent): StoredChatEvent {
        // 序号跟着 INSERT 的发号事务走：识图等异步处理期间消息还没进入时间线，不该提前占号。
        val seq = sequences.nextInTransaction()
        val id = ChatEventsTable.insert {
            it[ChatEventsTable.seq] = seq
            it[chatId] = event.chatId
            it[messageId] = event.payload.messageIdOrNull()
            it[receivedAtMs] = event.receivedAt.toEpochMilliseconds()
            it[occurredAtMs] = event.occurredAt.toEpochMilliseconds()
            it[text] = event.payload.searchableText()
            it[payload] = json.encodeToString<ChatEventPayload>(event.payload)
        }[ChatEventsTable.id]
        return StoredChatEvent(id = id, seq = seq, event = event)
    }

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
                ChatEventsTable.seq to SortOrder.ASC,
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

    /** 按序号游标加载之后的事件，避免冷启动或压缩后全量回放历史。 */
    suspend fun loadAfter(
        chatId: String,
        after: TimelineCursor? = null,
    ): List<StoredChatEvent> = withContext(Dispatchers.IO) {
        val rows = transaction(database) {
            ChatEventsTable.selectAll()
                .where { ChatEventsTable.chatId eq chatId }
                .andAfterCursor(ChatEventsTable.seq, after)
                .orderBy(ChatEventsTable.seq to SortOrder.ASC)
                .toList()
        }
        rows.map { row ->
            StoredChatEvent(
                id = row[ChatEventsTable.id],
                seq = row[ChatEventsTable.seq],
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

    /**
     * 取指定消息最后一次出现的附件列表，供 `download_attachment` 按 file-id 定位附件。
     *
     * 编辑事件会替换附件列表，所以按事件顺序取最后一个带附件的消息或编辑事件。
     * 消息不存在时返回 null；同一 `messageId` 跨 chat 可能重复，查询必须带 [chatId]。
     */
    suspend fun loadMessageAttachments(
        chatId: String,
        messageId: String,
    ): List<ChatAttachment>? = withContext(Dispatchers.IO) {
        val payloads = transaction(database) {
            ChatEventsTable.selectAll()
                .where {
                    (ChatEventsTable.chatId eq chatId) and
                        (ChatEventsTable.messageId eq messageId)
                }
                .orderBy(ChatEventsTable.seq to SortOrder.DESC)
                .map { it[ChatEventsTable.payload] }
        }
        payloads.firstNotNullOfOrNull { raw ->
            when (val decoded = json.decodeFromString<ChatEventPayload>(raw)) {
                is ChatEventPayload.Message -> decoded.attachments
                is ChatEventPayload.Edit -> decoded.attachments
                else -> null
            }
        }
    }
}
