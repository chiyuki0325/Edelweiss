package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.ChatTimeline
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.Projector
import java.sql.Connection
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.Database

/** v2 已有全局时钟。旧事件的 seq 留在投影结果上，原始事件的 id 保持不变。 */
internal fun migrateChatHistory(connection: Connection, database: Database, legacyAppendOnly: Set<String>) {
    connection.createStatement().use { sql ->
        val version = sql.executeQuery("PRAGMA user_version").use {
            check(it.next())
            it.getInt(1)
        }
        if (version >= 3) return
        val hasModes = sql.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='chat_modes'",
        ).use { it.next() }
        if (hasModes) {
            sql.executeUpdate("INSERT INTO chats(chat_id, offline) SELECT chat_id, offline FROM chat_modes")
            sql.executeUpdate("DROP TABLE chat_modes")
        }
        val oldEvents = sql.executeQuery("PRAGMA table_info(chat_events)").use {
            buildSet { while (it.next()) add(it.getString("name")) }
        }
        if ("seq" in oldEvents) {
            sql.executeUpdate("INSERT OR IGNORE INTO chats(chat_id) SELECT DISTINCT chat_id FROM chat_events")
            val repo = ChatEventRepository(database)
            val cutoffs = sql.executeQuery("SELECT agent_id, cutoff_seq FROM agent_compactions").use {
                buildMap { while (it.next()) put(it.getString(1), it.getLong(2)) }
            }
            val ids = sql.executeQuery("SELECT DISTINCT chat_id FROM chat_events").use {
                buildList { while (it.next()) add(it.getString(1)) }
            }
            for (id in ids) {
                migrateChat(connection, repo, id, cutoffs["chat:$id"] ?: 0, id in legacyAppendOnly)
            }
            val indexes = sql.executeQuery(
                """SELECT DISTINCT l.name FROM pragma_index_list('chat_events') l,
                   pragma_index_info(l.name) i WHERE i.name IN ('seq','text')""",
            ).use { buildList { while (it.next()) add(it.getString(1)) } }
            indexes.forEach { sql.executeUpdate("DROP INDEX \"" + it.replace("\"", "\"\"") + "\"") }
            sql.executeUpdate("ALTER TABLE chat_events DROP COLUMN seq")
            if ("text" in oldEvents) sql.executeUpdate("ALTER TABLE chat_events DROP COLUMN text")
            sql.executeUpdate("CREATE INDEX IF NOT EXISTS chat_events_chat_id_id ON chat_events(chat_id, id)")
        }
        val fields = sql.executeQuery("PRAGMA table_info(agent_compactions)").use {
            buildSet { while (it.next()) add(it.getString("name")) }
        }
        for (field in listOf("cursors_json", "states_json")) {
            if (field in fields) sql.executeUpdate("ALTER TABLE agent_compactions DROP COLUMN $field")
        }
        // 迁移时存量历史一律已读且已处理，保留原来的摘要和 cutoff_seq。
        sql.executeUpdate(
            """
            INSERT INTO agent_progress(agent_id, read_up_to_seq, handled_up_to_seq)
            SELECT agents.id, clock.last_seq, clock.last_seq
            FROM clock CROSS JOIN (
                SELECT 'chat:' || chat_id AS id FROM chats
                UNION SELECT 'chat:' || chat_id FROM chat_events
                UNION SELECT agent_id FROM agent_steps
                UNION SELECT agent_id FROM agent_compactions
                UNION SELECT agent_id FROM background_tasks
                UNION SELECT from_agent FROM agent_messages
                UNION SELECT to_agent FROM agent_messages
            ) agents WHERE clock.id = 1
            """.trimIndent(),
        )
        sql.execute("PRAGMA user_version = 3")
    }
}

private fun migrateChat(
    db: Connection,
    repo: ChatEventRepository,
    chatId: String,
    cutoff: Long,
    appendOnly: Boolean,
) {
    val timeline = ChatTimeline(chatId)
    val json = Json { ignoreUnknownKeys = true }
    var crossed = false
    db.prepareStatement(
        "SELECT seq, received_at_ms, occurred_at_ms, payload FROM chat_events WHERE chat_id = ? ORDER BY seq",
    ).use { query ->
        query.setString(1, chatId)
        query.executeQuery().use { rows ->
            while (rows.next()) {
                val seq = rows.getLong(1)
                if (!crossed && seq > cutoff) {
                    timeline.compact(cutoff)
                    crossed = true
                }
                val event = ChatEvent(
                    chatId,
                    Instant.fromEpochMilliseconds(rows.getLong(2)),
                    Instant.fromEpochMilliseconds(rows.getLong(3)),
                    json.decodeFromString<ChatEventPayload>(rows.getString(4)),
                )
                val original = event.payload.messageIdOrNull()?.let(timeline::original)
                if (!appendOnly && original == null &&
                    (event.payload is ChatEventPayload.Edit || event.payload is ChatEventPayload.Delete)
                ) continue
                val change = Projector { seq }.project(event, timeline, if (appendOnly) Long.MAX_VALUE else 0L)
                // 旧记录只有一个位置，留给原消息，不给派生的改名记录重新编号。
                val mutation = change.copy(appended = change.appended.filterNot { it is ContextNode.UserRenamed })
                repo.apply(chatId, mutation, timeline.compactedTitle)
                timeline.apply(mutation)
            }
        }
    }
    repo.saveTitle(timeline, cutoff)
}
