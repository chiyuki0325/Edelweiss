package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.chat.migration.restoreLegacyChats
import java.sql.Connection
import org.jetbrains.exposed.v1.jdbc.Database

/** 建表后按 `PRAGMA user_version` 依次补跑 v2 -> v3 和 v3 -> v4 迁移。 */
internal fun migrateChatHistory(connection: Connection, database: Database, legacyAppendOnly: Set<String>) {
    connection.createStatement().use { sql ->
        var version = sql.executeQuery("PRAGMA user_version").use {
            check(it.next())
            it.getInt(1)
        }
        if (version < 3) {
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
                val cutoffs = sql.executeQuery("SELECT agent_id, cutoff_seq FROM agent_compactions").use {
                    buildMap { while (it.next()) put(it.getString(1), it.getLong(2)) }
                }
                val ids = sql.executeQuery("SELECT DISTINCT chat_id FROM chat_events").use {
                    buildList { while (it.next()) add(it.getString(1)) }
                }
                restoreLegacyChats(connection, database, ids, cutoffs, legacyAppendOnly)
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
            version = 3
        }
        if (version < 4) {
            val userColumns = sql.executeQuery("PRAGMA table_info(chat_users)").use {
                buildSet { while (it.next()) add(it.getString("name")) }
            }
            if ("tag" !in userColumns) sql.executeUpdate("ALTER TABLE chat_users ADD COLUMN tag TEXT NULL")
            if ("role" !in userColumns) sql.executeUpdate("ALTER TABLE chat_users ADD COLUMN role TEXT NULL")
            sql.executeUpdate(
                """
                UPDATE chat_timeline
                SET kind = 'user_updated',
                    payload = json_set(payload, '$.type', 'user_updated')
                WHERE kind = 'user_renamed'
                """.trimIndent(),
            )
            sql.execute("PRAGMA user_version = 4")
        }
    }
}
