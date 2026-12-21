package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.chat.migration.restoreLegacyChats
import java.sql.Connection

/** v2 -> v3：创建 v3 聊天投影表，将旧 `chat_events` 回放为 `chat_timeline` 并初始化已读进度。 */
internal fun migrateToV3(connection: Connection, legacyAppendOnly: Set<String>) {
    connection.createStatement().use { sql ->
        sql.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS chats (
                chat_id TEXT PRIMARY KEY,
                compacted_title TEXT NULL,
                current_title TEXT NULL,
                offline BOOLEAN DEFAULT 0 NOT NULL
            )
            """.trimIndent(),
        )
        sql.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS chat_users (
                chat_id TEXT NOT NULL,
                user_id TEXT NOT NULL,
                display_name TEXT NOT NULL,
                username TEXT NULL,
                is_bot BOOLEAN NOT NULL,
                PRIMARY KEY (chat_id, user_id)
            )
            """.trimIndent(),
        )
        sql.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS chat_timeline (
                seq BIGINT PRIMARY KEY,
                chat_id TEXT NOT NULL,
                message_id TEXT NULL,
                kind TEXT NOT NULL,
                received_at_ms BIGINT NOT NULL,
                occurred_at_ms BIGINT NOT NULL,
                text TEXT NULL,
                payload TEXT NOT NULL
            )
            """.trimIndent(),
        )
        sql.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS agent_progress (
                agent_id TEXT PRIMARY KEY,
                read_up_to_seq BIGINT DEFAULT 0 NOT NULL,
                handled_up_to_seq BIGINT DEFAULT 0 NOT NULL
            )
            """.trimIndent(),
        )

        val tables = connection.userTableNames()
        if ("chat_modes" in tables) {
            sql.executeUpdate("INSERT OR IGNORE INTO chats(chat_id, offline) SELECT chat_id, offline FROM chat_modes")
            sql.executeUpdate("DROP TABLE chat_modes")
        }

        if ("chat_events" in tables) {
            val oldEvents = connection.columnNames("chat_events")
            if ("seq" in oldEvents) {
                sql.executeUpdate("INSERT OR IGNORE INTO chats(chat_id) SELECT DISTINCT chat_id FROM chat_events")
                val cutoffs = if ("agent_compactions" in tables) {
                    sql.executeQuery("SELECT agent_id, cutoff_seq FROM agent_compactions").use {
                        buildMap { while (it.next()) put(it.getString(1), it.getLong(2)) }
                    }
                } else {
                    emptyMap()
                }
                val ids = sql.executeQuery("SELECT DISTINCT chat_id FROM chat_events").use {
                    buildList { while (it.next()) add(it.getString(1)) }
                }
                restoreLegacyChats(connection, ids, cutoffs, legacyAppendOnly)
                val indexes = sql.executeQuery(
                    """SELECT DISTINCT l.name FROM pragma_index_list('chat_events') l,
                       pragma_index_info(l.name) i WHERE i.name IN ('seq','text')""",
                ).use { buildList { while (it.next()) add(it.getString(1)) } }
                indexes.forEach { sql.executeUpdate("DROP INDEX \"" + it.replace("\"", "\"\"") + "\"") }
                sql.executeUpdate("ALTER TABLE chat_events DROP COLUMN seq")
                if ("text" in oldEvents) sql.executeUpdate("ALTER TABLE chat_events DROP COLUMN text")
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS chat_events_chat_id_id ON chat_events(chat_id, id)")
            }
        }

        if ("agent_compactions" in tables) {
            val fields = connection.columnNames("agent_compactions")
            for (field in listOf("cursors_json", "states_json")) {
                if (field in fields) sql.executeUpdate("ALTER TABLE agent_compactions DROP COLUMN $field")
            }
        }

        if ("clock" in tables) {
            val agentSubqueries = buildList {
                add("SELECT 'chat:' || chat_id AS id FROM chats")
                if ("chat_events" in tables) add("SELECT 'chat:' || chat_id FROM chat_events")
                if ("agent_steps" in tables) add("SELECT agent_id FROM agent_steps")
                if ("agent_compactions" in tables) add("SELECT agent_id FROM agent_compactions")
                if ("background_tasks" in tables) add("SELECT agent_id FROM background_tasks")
                if ("agent_messages" in tables) {
                    add("SELECT from_agent FROM agent_messages")
                    add("SELECT to_agent FROM agent_messages")
                }
            }
            // 迁移时存量历史一律已读且已处理，保留原来的摘要和 cutoff_seq。
            sql.executeUpdate(
                """
                INSERT OR IGNORE INTO agent_progress(agent_id, read_up_to_seq, handled_up_to_seq)
                SELECT agents.id, clock.last_seq, clock.last_seq
                FROM clock CROSS JOIN (
                    ${agentSubqueries.joinToString("\n                    UNION ")}
                ) agents WHERE clock.id = 1
                """.trimIndent(),
            )
        }
        sql.execute("PRAGMA user_version = 3")
    }
}

/** v3 -> v4：为 `chat_users` 补 `tag` / `role`，并将旧 `user_renamed` 节点改写为 `user_updated`。 */
internal fun migrateToV4(connection: Connection) {
    connection.createStatement().use { sql ->
        val tables = connection.userTableNames()
        if ("chat_users" in tables) {
            val userColumns = connection.columnNames("chat_users")
            if ("tag" !in userColumns) sql.executeUpdate("ALTER TABLE chat_users ADD COLUMN tag TEXT NULL")
            if ("role" !in userColumns) sql.executeUpdate("ALTER TABLE chat_users ADD COLUMN role TEXT NULL")
        }
        if ("chat_timeline" in tables) {
            val timelineColumns = connection.columnNames("chat_timeline")
            if ("payload" in timelineColumns) {
                sql.executeUpdate(
                    """
                    UPDATE chat_timeline
                    SET kind = 'user_updated',
                        payload = json_set(payload, '$.type', 'user_updated')
                    WHERE kind = 'user_renamed'
                    """.trimIndent(),
                )
            }
        }
        sql.execute("PRAGMA user_version = 4")
    }
}
