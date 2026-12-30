package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.database.tables.ChatMessagesTable as Messages
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.SenderObservation
import ink.chyk.edelweiss.chat.model.mergeObservation
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.MessageSnapshot
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatTimelineTable as Nodes
import ink.chyk.edelweiss.database.tables.ChatUsersTable as Users
import ink.chyk.edelweiss.database.tables.ChatsTable as Chats
import ink.chyk.edelweiss.database.toEpochNanos
import java.sql.Connection
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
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
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

class ChatEventRepository(
    private val database: Database,
    private val sequences: SequenceRepository = SequenceRepository(database),
    private val blocked: BlockedUserPolicy = BlockedUserPolicy(emptyMap()),
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    //region 事件归档与投影

    /** 事件归档、领号、投影写入和 OneBot 收件箱交接共用一个事务。 */
    suspend fun <T> write(block: Write.() -> T): T = withContext(Dispatchers.IO) {
        transaction(database) { Write().block() }
    }

    inner class Write internal constructor() {
        /** 归档和实时投影使用同一份发送者快照，后续资料变化只影响新事件。 */
        fun archive(event: ChatEvent): ArchivedChatEvent {
            val payload = when (val input = event.payload) {
                is ChatEventPayload.Message -> input.copy(
                    sender = normalizeSender(event.chatId, input.sender, input.senderObservation),
                    senderObservation = null,
                )
                is ChatEventPayload.Edit -> input.copy(
                    sender = normalizeSender(event.chatId, input.sender, input.senderObservation),
                    senderObservation = null,
                )
                else -> input
            }
            val eventId = ChatEventsTable.insert {
                it[chatId] = event.chatId
                it[messageId] = payload.messageIdOrNull()
                it[receivedAtNs] = event.receivedAt.toEpochNanos()
                it[occurredAtNs] = event.occurredAt.toEpochNanos()
                it[ChatEventsTable.payload] = json.encodeToString<ChatEventPayload>(payload)
            }[ChatEventsTable.id]
            val normalized = event.copy(payload = payload)
            val rowId = indexMessage(normalized, eventId)
            val target = when (payload) {
                is ChatEventPayload.Message -> payload.replyToMessageId
                is ChatEventPayload.Service -> (payload.action as? ChatServiceAction.MessagePinned)?.messageId
                is ChatEventPayload.Reaction -> payload.messageId
                else -> null
            }
            val row = target?.let { id ->
                Messages.selectAll().where {
                    (Messages.chatId eq event.chatId) and (Messages.platformId eq id)
                }.singleOrNull()
            }
            val preview = if (row != null && payload !is ChatEventPayload.Reaction) snapshot(row) else null
            return ArchivedChatEvent(normalized, eventId, rowId, row?.get(Messages.id), preview)
        }

        private fun snapshot(row: ResultRow): MessageSnapshot? {
            if (row[Messages.deleted] != null) return null
            val chatId = row[Messages.chatId]
            val origin = row[Messages.original] ?: return null
            val message = payload(chatId, origin) as? ChatEventPayload.Message ?: return null
            if (blocked.isBlocked(chatId, message.sender?.id)) return null
            val contentId = row[Messages.content] ?: return null
            val content = if (contentId == origin) message.content else {
                val edit = payload(chatId, contentId) as? ChatEventPayload.Edit ?: return null
                if (blocked.isBlocked(chatId, edit.sender?.id)) return null
                edit.content
            }
            return MessageSnapshot(message.sender, content)
        }

        private fun normalizeSender(id: String, sender: ChatUser?, observation: SenderObservation?): ChatUser? {
            if (sender == null) return null
            val previous = Users.selectAll().where {
                (Users.chatId eq id) and (Users.userId eq sender.id)
            }.singleOrNull()?.let(::readUser)
            val user = sender.mergeObservation(previous, observation)
            if (user != previous) Users.upsert {
                it[chatId] = id
                it[userId] = user.id
                it[displayName] = user.displayName
                it[username] = user.username
                it[isBot] = user.isBot
                it[tag] = user.tag
                it[role] = user.role
            }
            return user
        }

        fun nextSeq(): Long = sequences.nextInTransaction()

        fun apply(id: String, mutation: ChatMutation, stableTitle: String?) {
            val connection = TransactionManager.current().connection.connection as Connection
            for (seq in mutation.removed) {
                check(Nodes.deleteWhere { Nodes.seq eq seq } == 1)
                ChatTimelineFts.delete(connection, seq)
            }
            for (node in mutation.replaced) {
                val text = node.searchableText()
                check(Nodes.update({ Nodes.seq eq node.seq }) {
                    ChatNodeMapping.write(node, it)
                    it[Nodes.text] = text
                } == 1)
                ChatTimelineFts.upsert(connection, node.seq, id, text)
            }
            for (node in mutation.appended) {
                val text = node.searchableText()
                Nodes.insert {
                    it[chatId] = id
                    ChatNodeMapping.write(node, it)
                    it[Nodes.text] = text
                }
                ChatTimelineFts.upsert(connection, node.seq, id, text)
            }
            mutation.title?.let { title ->
                Chats.update({ Chats.chatId eq id }) {
                    it[currentTitle] = title
                    it[compactedTitle] = stableTitle ?: title
                }
            }
        }
    }

    /** 在保存摘要的事务内同步切点处的群名。 */
    fun saveTitle(chatId: String, title: String?) {
        Chats.update({ Chats.chatId eq chatId }) {
            it[compactedTitle] = title
        }
    }

    data class History(
        val nodes: List<ChatNode>,
        val members: List<ChatUser>,
        val compactedTitle: String?,
        val currentTitle: String?,
    )

    suspend fun loadHistory(chatId: String, cutoff: Long): History = withContext(Dispatchers.IO) {
        val (state, members, rows) = transaction(database) {
            Chats.insertIgnore { it[Chats.chatId] = chatId }
            val state = Chats.selectAll().where { Chats.chatId eq chatId }.single()
            val members = Users.selectAll().where { Users.chatId eq chatId }.map(::readUser)
            val rows = Nodes.selectAll().where { (Nodes.chatId eq chatId) and (Nodes.seq greater cutoff) }
                .orderBy(Nodes.seq).toList()
            Triple(state, members, rows)
        }
        History(
            nodes = rows.map(ChatNodeMapping::read),
            members = members,
            compactedTitle = state[Chats.compactedTitle],
            currentTitle = state[Chats.currentTitle],
        )
    }

    suspend fun findMessageId(chatId: String, id: Long): String? = withContext(Dispatchers.IO) {
        transaction(database) {
            Messages.select(Messages.platformId).where {
                (Messages.chatId eq chatId) and (Messages.id eq id)
            }.singleOrNull()?.get(Messages.platformId)
        }
    }

    suspend fun attachment(chatId: String, eventId: Long, index: Int): ChatAttachment? = withContext(Dispatchers.IO) {
        transaction(database) {
            val payload = payload(chatId, eventId) ?: return@transaction null
            when (payload) {
                is ChatEventPayload.Message -> payload.attachments.getOrNull(index)
                    ?.takeUnless { blocked.isBlocked(chatId, payload.sender?.id) }
                is ChatEventPayload.Edit -> {
                    if (blocked.isBlocked(chatId, payload.sender?.id)) return@transaction null
                    val originalId = Messages.select(Messages.original).where {
                        (Messages.chatId eq chatId) and (Messages.platformId eq payload.messageId)
                    }.singleOrNull()?.get(Messages.original)
                    val original = originalId?.let { payload(chatId, it) }
                    if (original is ChatEventPayload.BlockedMessage ||
                        original is ChatEventPayload.Message && blocked.isBlocked(chatId, original.sender?.id)
                    ) return@transaction null
                    payload.attachments.getOrNull(index)
                }
                else -> null
            }
        }
    }

    private fun payload(chatId: String, eventId: Long): ChatEventPayload? =
        ChatEventsTable.select(ChatEventsTable.payload).where {
            (ChatEventsTable.chatId eq chatId) and (ChatEventsTable.id eq eventId)
        }.singleOrNull()?.let { json.decodeFromString<ChatEventPayload>(it[ChatEventsTable.payload]) }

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
                query.andWhere { ChatEventsTable.receivedAtNs greaterEq since.toEpochNanos() }
            }
            query.orderBy(
                ChatEventsTable.id to SortOrder.ASC,
            ).toList()
        }
        rows.map { row ->
            ChatEvent(
                chatId = row[ChatEventsTable.chatId],
                receivedAt = instantFromEpochNanos(row[ChatEventsTable.receivedAtNs]),
                occurredAt = instantFromEpochNanos(row[ChatEventsTable.occurredAtNs]),
                payload = json.decodeFromString<ChatEventPayload>(row[ChatEventsTable.payload]),
            )
        }
    }

    suspend fun isMessageFromMyself(chatId: String, messageId: String): Boolean? = withContext(Dispatchers.IO) {
        transaction(database) {
            Messages.select(Messages.original, Messages.isMyself).where {
                (Messages.chatId eq chatId) and (Messages.platformId eq messageId)
            }.singleOrNull()?.takeIf { it[Messages.original] != null }?.get(Messages.isMyself)
        }
    }

    //endregion
}

private fun readUser(row: ResultRow) = ChatUser(
    id = row[Users.userId],
    displayName = row[Users.displayName],
    isBot = row[Users.isBot],
    username = row[Users.username],
    tag = row[Users.tag],
    role = row[Users.role],
)
