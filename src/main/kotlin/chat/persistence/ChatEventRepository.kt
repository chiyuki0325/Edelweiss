package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.database.tables.ChatMessagesTable as Messages
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.SenderObservation
import ink.chyk.edelweiss.chat.model.mergeObservation
import ink.chyk.edelweiss.chat.observation.MessageSnapshot
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatObservationsTable as Observations
import ink.chyk.edelweiss.database.tables.ChatUsersTable as Users
import ink.chyk.edelweiss.database.tables.ChatsTable as Chats
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.toEpochNanos
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

internal val chatJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

internal fun readChatEvent(row: ResultRow) = ChatEvent(
    chatId = row[ChatEventsTable.chatId],
    receivedAt = instantFromEpochNanos(row[ChatEventsTable.receivedAtNs]),
    occurredAt = instantFromEpochNanos(row[ChatEventsTable.occurredAtNs]),
    payload = chatJson.decodeFromString<ChatEventPayload>(row[ChatEventsTable.payload]),
)

class ChatEventRepository(
    private val database: Database,
    private val blocked: BlockedUserPolicy = BlockedUserPolicy(emptyMap()),
) {
    internal suspend fun observationCursor(agentId: String, chatId: String): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            Observations.select(Observations.cursor).where {
                (Observations.agentId eq agentId) and (Observations.chatId eq chatId)
            }.singleOrNull()?.get(Observations.cursor) ?: 0L
        }
    }

    internal fun observation(
        ids: MessageIdMapper,
        items: ChatItemProjection,
        onObserved: (Long, Set<Long>) -> Unit = { _, _ -> },
    ) = ChatObservation(database, ids, blocked, items, onObserved)

    //region 事件归档与投影

    /** 事件归档、消息索引和 OneBot 收件箱交接共用一个事务。 */
    suspend fun <T> write(block: Write.() -> T): T = withContext(Dispatchers.IO) {
        transaction(database) { Write().block() }
    }

    inner class Write internal constructor() {
        /** 归档和观察使用同一份发送者快照，后续资料变化只影响新事件。 */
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
            // 仅有入群、管理操作或表情记录的人也需要稳定的编号。此类事件的资料可能只有 ID。
            if (payload is ChatEventPayload.Service || payload is ChatEventPayload.Reaction) {
                for (user in payload.participants()) Users.insertIgnore {
                    it[chatId] = event.chatId
                    it[userId] = user.id
                    it[displayName] = user.displayName
                    it[isBot] = user.isBot
                }
            }
            val eventId = ChatEventsTable.insert {
                it[chatId] = event.chatId
                it[messageId] = payload.messageIdOrNull()
                it[receivedAtNs] = event.receivedAt.toEpochNanos()
                it[occurredAtNs] = event.occurredAt.toEpochNanos()
                it[ChatEventsTable.payload] = chatJson.encodeToString<ChatEventPayload>(payload)
            }[ChatEventsTable.id]
            val title = ((payload as? ChatEventPayload.Service)?.action as? ChatServiceAction.ChatRenamed)?.newTitle
            if (title != null) Chats.upsert(onUpdateExclude = listOf(Chats.offline)) {
                it[chatId] = event.chatId
                it[currentTitle] = title
            }
            val normalized = event.copy(payload = payload)
            val indexed = indexMessage(normalized, eventId)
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
            return ArchivedChatEvent(normalized, eventId, indexed?.id, row?.get(Messages.id), preview, indexed?.isNew == true)
        }

        internal fun snapshot(row: ResultRow): MessageSnapshot? {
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
            if (user != previous) Users.upsert(Users.chatId, Users.userId) {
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

    }

    suspend fun title(chatId: String): String? = withContext(Dispatchers.IO) {
        transaction(database) {
            Chats.select(Chats.currentTitle).where { Chats.chatId eq chatId }.singleOrNull()?.get(Chats.currentTitle)
        }
    }

    suspend fun isBot(chatId: String, userId: String): Boolean = withContext(Dispatchers.IO) {
        transaction(database) {
            Users.select(Users.isBot).where { (Users.chatId eq chatId) and (Users.userId eq userId) }
                .singleOrNull()?.get(Users.isBot) == true
        }
    }

    suspend fun review(chatId: String, replyTo: String?, limit: Int): List<MessageSnapshot> = withContext(Dispatchers.IO) {
        transaction(database) {
            val query = Messages.selectAll().where {
                (Messages.chatId eq chatId) and Messages.original.isNotNull() and Messages.deleted.isNull()
            }
            if (replyTo != null) query.andWhere { Messages.platformId eq replyTo }
            else query.andWhere { (Messages.isMyself eq false) and (Messages.isSelfSent eq false) }
            val reader = Write()
            query.orderBy(Messages.original to SortOrder.DESC).asSequence()
                .mapNotNull(reader::snapshot).take(limit).toList().asReversed()
        }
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
        }.singleOrNull()?.let { chatJson.decodeFromString<ChatEventPayload>(it[ChatEventsTable.payload]) }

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
        rows.map(::readChatEvent)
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
