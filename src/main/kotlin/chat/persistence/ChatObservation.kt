package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatRecord
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.observation.projectChat
import ink.chyk.edelweiss.database.tables.ChatEventsTable as Events
import ink.chyk.edelweiss.database.tables.ChatMessagesTable as Messages
import ink.chyk.edelweiss.database.tables.ChatObservationsTable as Observations
import ink.chyk.edelweiss.database.tables.ChatsTable as Chats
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
    private val chatId: String,
    private val blocked: BlockedUserPolicy,
    private val renderer: ChatRenderer,
) {
    private val ids = MessageIdMapper(chatId)

    suspend fun observe(session: Session) {
        require(session is SqliteSession) { "Chat observation requires a persistent Session" }
        session.appendObservation(database) { compactionId ->
            val state = Observations.selectAll().where {
                (Observations.agentId eq session.agentId) and (Observations.chatId eq chatId)
            }.singleOrNull()
            val cursor = state?.get(Observations.cursor) ?: 0L
            val incoming = Events.selectAll().where { (Events.chatId eq chatId) and (Events.id greater cursor) }
                .orderBy(Events.id to SortOrder.ASC).map(::record)
            if (incoming.isEmpty() && state != null && state[Observations.lastCompactionId] == compactionId) {
                return@appendObservation emptyList()
            }
            val seen = if (state != null && state[Observations.lastCompactionId] == compactionId) {
                chatJson.decodeFromString<Map<String, ChatUser>>(state[Observations.seenUsers])
            } else emptyMap()

            val (prior, rowIds) = references(incoming, cursor)
            val projection = projectChat(prior + incoming, cursor, seen, rowIds, blocked)
            val items = buildList {
                if (state == null) {
                    val title = Chats.select(Chats.currentTitle).where { Chats.chatId eq chatId }
                        .singleOrNull()?.get(Chats.currentTitle)
                    add(ModelItem.of(renderer.renderMeta(chatId, title)))
                }
                for (node in projection.nodes) {
                    renderer.render(node, ids)?.let { add(ModelItem.of(it)) }
                }
            }
            Observations.upsert {
                it[agentId] = session.agentId
                it[Observations.chatId] = this@ChatObservation.chatId
                it[Observations.cursor] = incoming.lastOrNull()?.id ?: cursor
                it[lastCompactionId] = compactionId
                it[seenUsers] = chatJson.encodeToString(projection.seenUsers)
            }
            items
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
