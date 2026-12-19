package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.database.kind
import ink.chyk.edelweiss.database.messageIdOrNull
import ink.chyk.edelweiss.database.relatedId
import ink.chyk.edelweiss.database.searchableText
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatTimelineTable as Nodes
import ink.chyk.edelweiss.database.tables.ChatUsersTable as Users
import ink.chyk.edelweiss.database.tables.ChatsTable as Chats
import ink.chyk.edelweiss.projector.ChatMutation
import ink.chyk.edelweiss.projector.ChatTimeline
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.Projector
import kotlin.time.Instant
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
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

class ChatEventRepository(
    private val database: Database,
    sequences: SequenceRepository = SequenceRepository(database),
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val projector = Projector(sequences::nextInTransaction)

    //region 事件归档与投影

    /** 调用者持有主 agent 的历史锁。OneBot 的收件箱记录在同一事务中交接。 */
    suspend fun append(
        event: ChatEvent,
        timeline: ChatTimeline,
        readUpToSeq: Long,
        onCommit: () -> Unit = {},
    ): StoredChatEvent = withContext(Dispatchers.IO) {
        val (id, mutation) = transaction(database) {
            val id = ChatEventsTable.insert {
                it[chatId] = event.chatId
                it[messageId] = event.payload.messageIdOrNull()
                it[receivedAtMs] = event.receivedAt.toEpochMilliseconds()
                it[occurredAtMs] = event.occurredAt.toEpochMilliseconds()
                it[payload] = json.encodeToString<ChatEventPayload>(event.payload)
            }[ChatEventsTable.id]
            val changes = projector.project(event, timeline, readUpToSeq)
            apply(event.chatId, changes, timeline.compactedTitle)
            onCommit()
            id to changes
        }
        timeline.apply(mutation)
        StoredChatEvent(id, event, mutation.appended.filterIsInstance<ContextNode.Message>().singleOrNull()?.seq)
    }

    internal fun apply(id: String, mutation: ChatMutation, stableTitle: String?) {
        for (seq in mutation.removed) {
            check(Nodes.deleteWhere { Nodes.seq eq seq } == 1)
        }
        for (node in mutation.replaced) {
            check(Nodes.update({ Nodes.seq eq node.seq }) {
                it[text] = node.searchableText()
                it[payload] = json.encodeToString<ContextNode>(node)
            } == 1)
        }
        for (node in mutation.appended) {
            Nodes.insert {
                it[seq] = node.seq
                it[chatId] = id
                it[messageId] = node.relatedId
                it[kind] = node.kind
                it[receivedAtMs] = node.receivedAt.toEpochMilliseconds()
                it[occurredAtMs] = node.occurredAt.toEpochMilliseconds()
                it[text] = node.searchableText()
                it[payload] = json.encodeToString<ContextNode>(node)
            }
        }
        mutation.user?.let { user ->
            Users.upsert {
                it[chatId] = id
                it[userId] = user.id
                it[displayName] = user.displayName
                it[username] = user.username
                it[isBot] = user.isBot
            }
        }
        mutation.title?.let { title ->
            Chats.update({ Chats.chatId eq id }) {
                it[currentTitle] = title
                it[compactedTitle] = stableTitle ?: title
            }
        }
    }

    /** 在保存摘要的事务内同步切点处的群名。 */
    fun saveTitle(timeline: ChatTimeline, cutoff: Long) {
        Chats.update({ Chats.chatId eq timeline.chatId }) {
            it[compactedTitle] = timeline.titleAt(cutoff)
        }
    }

    suspend fun restore(timeline: ChatTimeline, cutoff: Long, blocked: BlockedUserPolicy) =
        withContext(Dispatchers.IO) {
            val id = timeline.chatId
            val (state, members, rows) = transaction(database) {
                Chats.insertIgnore { it[chatId] = id }
                val state = Chats.selectAll().where { Chats.chatId eq id }.single()
                val members = Users.selectAll().where { Users.chatId eq id }.map {
                    ChatUser(it[Users.userId], it[Users.displayName], it[Users.isBot], it[Users.username])
                }
                val rows = Nodes.selectAll().where { (Nodes.chatId eq id) and (Nodes.seq greater cutoff) }
                    .orderBy(Nodes.seq).map { it[Nodes.payload] }
                Triple(state, members, rows)
            }
            val nodes = rows.mapNotNull { blocked.redact(id, json.decodeFromString<ContextNode>(it)) }
            timeline.restore(nodes, members, state[Chats.compactedTitle], state[Chats.currentTitle])
        }

    //endregion

    //region 事件档案查询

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
                .orderBy(ChatEventsTable.id to SortOrder.DESC)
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

    //endregion
}
