package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.agent.Observation
import ink.chyk.edelweiss.agent.ObservationContext
import ink.chyk.edelweiss.agent.ObservationSource
import kotlin.time.Instant
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatNode
import ink.chyk.edelweiss.chat.observation.ChatRecord
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.chat.observation.projectChat
import ink.chyk.edelweiss.database.tables.ChatEventsTable as Events
import ink.chyk.edelweiss.database.tables.ChatMessagesTable as Messages
import ink.chyk.edelweiss.database.tables.ChatObservationsTable as Observations
import ink.chyk.edelweiss.database.tables.ChatsTable as Chats
import ink.chyk.edelweiss.database.tables.ChatUsersTable as Users
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

internal class ChatObservation(
    private val database: Database,
    private val ids: MessageIdMapper,
    private val blocked: BlockedUserPolicy,
    private val items: ChatItemProjection,
    private val onObserved: (Long, Set<Long>) -> Unit,
) : ObservationSource {
    private val chatId = ids.chatId

    override suspend fun observe(context: ObservationContext): List<Observation> {
        require(context.database === database) { "Chat observation requires the same SQLite database" }
        val compactionId = context.lastCompactionId
        val state = Observations.selectAll().where {
            (Observations.agentId eq context.agentId) and (Observations.chatId eq chatId)
        }.singleOrNull()
        val cursor = state?.get(Observations.cursor) ?: 0L
        val incoming = Events.selectAll().where { (Events.chatId eq chatId) and (Events.id greater cursor) }
            .orderBy(Events.id to SortOrder.ASC).map(::record)
        val through = incoming.lastOrNull()?.id ?: cursor
        val observedMessages = mutableSetOf<Long>()
        context.afterCommit { onObserved(through, observedMessages) }
        if (incoming.isEmpty() && state != null && state[Observations.lastCompactionId] == compactionId) {
            return emptyList()
        }
        val seen = if (state != null && state[Observations.lastCompactionId] == compactionId) {
            chatJson.decodeFromString<Map<String, ChatUser>>(state[Observations.seenUsers])
        } else emptyMap()

        val (prior, rowIds) = references(incoming, cursor)
        val records = prior + incoming
        val projection = projectChat(records, cursor, seen, rowIds, blocked)
        val projector = if (ids.usesShortIds) items.withShortIds(userIds(records)) else items
        val batch = buildList {
            if (state == null) {
                val title = Chats.select(Chats.currentTitle).where { Chats.chatId eq chatId }
                    .singleOrNull()?.get(Chats.currentTitle)
                add(Observation(Instant.DISTANT_PAST, items.meta(chatId, title)))
            }
            for (group in projection.nodes.groupBy { it.eventId }.values) {
                val visible = group.mapNotNull { node ->
                    val item = projector.project(node, ids) ?: return@mapNotNull null
                    if (node is ChatNode.Message && !node.message.isMyself && node.deletedAt == null) {
                        node.messageRowId?.let(observedMessages::add)
                    }
                    item
                }
                if (visible.isNotEmpty()) add(Observation(group.first().receivedAt, visible))
            }
        }
        Observations.upsert {
            it[agentId] = context.agentId
            it[Observations.chatId] = this@ChatObservation.chatId
            it[Observations.cursor] = through
            it[lastCompactionId] = compactionId
            it[seenUsers] = chatJson.encodeToString(projection.seenUsers)
        }
        return batch
    }

    private fun userIds(records: List<ChatRecord>): Map<String, String> = buildMap {
        val users = records.flatMapTo(mutableSetOf()) { record -> record.event.payload.participants().map { it.id } }
        for (chunk in users.chunked(500)) {
            Users.select(Users.userId, Users.id).where {
                (Users.chatId eq chatId) and (Users.userId inList chunk)
            }.forEach { put(it[Users.userId], "u${it[Users.id]}") }
        }
    }

    private fun record(row: ResultRow) = ChatRecord(row[Events.id], readChatEvent(row))

    /** 只取本批涉及的旧消息。当前正文指针可能已经越过引用发生时的版本。 */
    private fun references(incoming: List<ChatRecord>, cursor: Long): Pair<List<ChatRecord>, Map<String, Long>> {
        val reactions = mutableSetOf<String>()
        val keys = buildSet {
            for ((_, event) in incoming) {
                val payload = event.payload
                if (payload is ChatEventPayload.Reaction) {
                    reactions.add(payload.messageId)
                    continue
                }
                payload.messageIdOrNull()?.let(::add)
                when (payload) {
                    is ChatEventPayload.Message -> payload.replyToMessageId?.let(::add)
                    is ChatEventPayload.Service -> (payload.action as? ChatServiceAction.MessagePinned)?.let { add(it.messageId) }
                    else -> Unit
                }
            }
        }
        val rowIds = mutableMapOf<String, Long>()
        val prior = mutableListOf<ChatRecord>()
        for (chunk in (keys + reactions).chunked(500)) {
            val previous = mutableListOf<String>()
            Messages.select(Messages.platformId, Messages.id, Messages.original)
                .where { (Messages.chatId eq chatId) and (Messages.platformId inList chunk) }
                .forEach { row ->
                    val key = row[Messages.platformId]
                    rowIds[key] = row[Messages.id]
                    if (key in keys && (row[Messages.original] ?: Long.MAX_VALUE) <= cursor) previous.add(key)
                }
            if (previous.isNotEmpty()) {
                Events.selectAll().where { (Events.chatId eq chatId) and (Events.id lessEq cursor) }
                    .andWhere { Events.messageId inList previous }
                    .orderBy(Events.id to SortOrder.ASC).mapTo(prior, ::record)
            }
        }
        prior.sortBy { it.id }
        return prior to rowIds
    }
}

internal fun ChatEventPayload.participants(): List<ChatUser> = when (this) {
    is ChatEventPayload.Message -> listOfNotNull(sender)
    is ChatEventPayload.Edit -> listOfNotNull(sender)
    is ChatEventPayload.Reaction -> listOfNotNull(sender)
    is ChatEventPayload.Service -> buildList {
        actor?.let(::add)
        when (val event = action) {
            is ChatServiceAction.MembersJoined -> addAll(event.members)
            is ChatServiceAction.MemberLeft -> add(event.member)
            is ChatServiceAction.MuteChanged -> event.member?.let(::add)
            is ChatServiceAction.MemberRoleChanged -> add(event.member)
            is ChatServiceAction.ChatRenamed, is ChatServiceAction.MessagePinned,
            ChatServiceAction.ChatPhotoChanged, ChatServiceAction.ChatPhotoDeleted -> Unit
        }
    }
    is ChatEventPayload.Delete, is ChatEventPayload.BlockedMessage -> emptyList()
}
