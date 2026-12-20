package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.agent.persistence.searchableText
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.chat.persistence.ChatNodeMapping
import ink.chyk.edelweiss.chat.persistence.searchableText
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.database.tables.ChatTimelineTable as Nodes
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import kotlinx.serialization.builtins.ListSerializer

/**
 * v4 -> v5 迁移。
 *
 * - `chat_timeline` 拆分为通用实体列 + 派生 `text` + `ext` 差集，时间优先从原 `ChatNode` JSON 恢复纳秒精度。
 * - `agent_steps` 增加 `text` 派生列，并将时间迁移为 Unix 纳秒。
 * - 其余持久化表的绝对时间统一迁移为 Unix 纳秒。
 */
internal fun migrateToV5(connection: Connection) {
    val tables = connection.userTableNames()

    if ("chat_timeline" in tables && "payload" in connection.columnNames("chat_timeline")) {
        migrateChatTimelineToV5(connection)
    }
    if ("chat_events" in tables && "received_at_ms" in connection.columnNames("chat_events")) {
        migrateChatEventsToV5(connection)
    }
    if ("agent_steps" in tables && "step_started_at_ms" in connection.columnNames("agent_steps")) {
        migrateAgentStepsToV5(connection)
    }
    if ("agent_messages" in tables && "at_ms" in connection.columnNames("agent_messages")) {
        migrateAgentMessagesToV5(connection)
    }
    if ("background_tasks" in tables && "started_at_ms" in connection.columnNames("background_tasks")) {
        migrateBackgroundTasksToV5(connection)
    }
    if ("agent_compactions" in tables && "updated_at_ms" in connection.columnNames("agent_compactions")) {
        migrateAgentCompactionsToV5(connection)
    }
    if ("onebot_inbox" in tables && "received_at_ms" in connection.columnNames("onebot_inbox")) {
        migrateOneBotInboxToV5(connection)
    }
    if ("media_descriptions" in tables && "updated_at_ms" in connection.columnNames("media_descriptions")) {
        migrateMediaDescriptionsToV5(connection)
    }
    if ("model_usage_hourly" in tables && "hour_start_ms" in connection.columnNames("model_usage_hourly")) {
        migrateModelUsageToV5(connection)
    }

    connection.executeSql("PRAGMA user_version = 5")
}

private fun migrateChatTimelineToV5(connection: Connection) {
    connection.executeSql(
        """
        CREATE TABLE _new_chat_timeline (
            seq BIGINT PRIMARY KEY,
            chat_id TEXT NOT NULL,
            kind TEXT NOT NULL,
            received_at_ns BIGINT NOT NULL,
            occurred_at_ns BIGINT NOT NULL,
            message_id TEXT NULL,
            sender_id TEXT NULL,
            sender_name TEXT NULL,
            sender_username TEXT NULL,
            sender_is_bot BOOLEAN NULL,
            reply_to_message_id TEXT NULL,
            text TEXT NULL,
            ext TEXT NOT NULL
        )
        """.trimIndent(),
    )

    val insert = connection.prepareStatement(
        """
        INSERT INTO _new_chat_timeline (
            seq, chat_id, kind, received_at_ns, occurred_at_ns,
            message_id, sender_id, sender_name, sender_username, sender_is_bot,
            reply_to_message_id, text, ext
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent(),
    )
    try {
        connection.prepareStatement("SELECT seq, chat_id, payload FROM chat_timeline ORDER BY seq").use { query ->
            query.executeQuery().use { rows ->
                while (rows.next()) {
                    val seq = rows.getLong(1)
                    val chatId = rows.getString(2)
                    val payload = rows.getString(3)
                    val node = ColumnMapping.MappingJson.decodeFromString<ChatNode>(payload)
                    check(node.seq == seq) {
                        "chat_timeline row seq=$seq does not match payload seq=${node.seq}"
                    }
                    val encoded = ChatNodeMapping.encode(node)
                    insert.setLong(1, encoded.getValue(Nodes.seq) as Long)
                    insert.setString(2, chatId)
                    insert.setString(3, encoded.getValue(Nodes.kind) as String)
                    insert.setLong(4, encoded.getValue(Nodes.receivedAtNs) as Long)
                    insert.setLong(5, encoded.getValue(Nodes.occurredAtNs) as Long)
                    insert.setNullableString(6, encoded[Nodes.messageId] as String?)
                    insert.setNullableString(7, encoded[Nodes.senderId] as String?)
                    insert.setNullableString(8, encoded[Nodes.senderName] as String?)
                    insert.setNullableString(9, encoded[Nodes.senderUsername] as String?)
                    insert.setNullableBoolean(10, encoded[Nodes.senderIsBot] as Boolean?)
                    insert.setNullableString(11, encoded[Nodes.replyToMessageId] as String?)
                    insert.setNullableString(12, node.searchableText())
                    insert.setString(13, encoded.getValue(Nodes.ext) as String)
                    insert.executeUpdate()
                }
            }
        }
    } finally {
        insert.close()
    }

    connection.replaceTable("chat_timeline", "_new_chat_timeline")
    connection.executeSql("CREATE INDEX chat_timeline_chat_id_seq ON chat_timeline (chat_id, seq)")
    connection.executeSql("CREATE INDEX chat_timeline_chat_id_message_id_seq ON chat_timeline (chat_id, message_id, seq)")
    connection.executeSql("CREATE INDEX chat_timeline_chat_id_sender_id_seq ON chat_timeline (chat_id, sender_id, seq)")
    connection.executeSql("CREATE INDEX chat_timeline_chat_id_occurred_at_ns_seq ON chat_timeline (chat_id, occurred_at_ns, seq)")
    connection.executeSql(
        """
        CREATE INDEX chat_timeline_chat_id_reply_to_message_id_seq
        ON chat_timeline (chat_id, reply_to_message_id, seq)
        WHERE reply_to_message_id IS NOT NULL
        """.trimIndent(),
    )
}

private fun migrateChatEventsToV5(connection: Connection) {
    connection.checkMillisInNanosRange("chat_events", "received_at_ms")
    connection.checkMillisInNanosRange("chat_events", "occurred_at_ms")
    val oldSeq = connection.sqliteSequence("chat_events")
    connection.executeSql(
        """
        CREATE TABLE _new_chat_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            chat_id TEXT NOT NULL,
            message_id TEXT NULL,
            received_at_ns BIGINT NOT NULL,
            occurred_at_ns BIGINT NOT NULL,
            payload TEXT NOT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_chat_events (id, chat_id, message_id, received_at_ns, occurred_at_ns, payload)
        SELECT id, chat_id, message_id, received_at_ms * $NANOS_PER_MILLI, occurred_at_ms * $NANOS_PER_MILLI, payload
        FROM chat_events
        """.trimIndent(),
    )
    connection.replaceTable("chat_events", "_new_chat_events")
    connection.executeSql("CREATE INDEX chat_events_chat_id_id ON chat_events (chat_id, id)")
    connection.executeSql("CREATE INDEX chat_events_chat_id_message_id ON chat_events (chat_id, message_id)")
    connection.preserveSqliteSequence("chat_events", oldSeq)
}

private fun migrateAgentStepsToV5(connection: Connection) {
    val oldSeq = connection.sqliteSequence("agent_steps")
    val entriesSerializer = ListSerializer(StepEntry.serializer())
    connection.executeSql(
        """
        CREATE TABLE _new_agent_steps (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            seq BIGINT NOT NULL,
            agent_id TEXT NOT NULL,
            step_started_at_ns BIGINT NOT NULL,
            committed_at_ns BIGINT NULL,
            status TEXT NOT NULL,
            entries TEXT NOT NULL,
            text TEXT NULL,
            input_tokens BIGINT NOT NULL,
            output_tokens BIGINT NOT NULL,
            model_name TEXT NOT NULL
        )
        """.trimIndent(),
    )
    val insert = connection.prepareStatement(
        """
        INSERT INTO _new_agent_steps (
            id, seq, agent_id, step_started_at_ns, committed_at_ns, status,
            entries, text, input_tokens, output_tokens, model_name
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent(),
    )
    try {
        connection.prepareStatement(
            """
            SELECT id, seq, agent_id, step_started_at_ms, committed_at_ms, status,
                   entries, input_tokens, output_tokens, model_name
            FROM agent_steps
            """.trimIndent(),
        ).use { query ->
            query.executeQuery().use { rows ->
                while (rows.next()) {
                    val entriesRaw = rows.getString(7)
                    val entries = ColumnMapping.MappingJson.decodeFromString(entriesSerializer, entriesRaw)
                    insert.setLong(1, rows.getLong(1))
                    insert.setLong(2, rows.getLong(2))
                    insert.setString(3, rows.getString(3))
                    insert.setLong(4, millisToNanosExact(rows.getLong(4)))
                    val committedMs = rows.getObject(5) as Number?
                    if (committedMs == null) {
                        insert.setNull(5, Types.BIGINT)
                    } else {
                        insert.setLong(5, millisToNanosExact(committedMs.toLong()))
                    }
                    insert.setString(6, rows.getString(6))
                    insert.setString(7, entriesRaw)
                    insert.setNullableString(8, entries.searchableText())
                    insert.setLong(9, rows.getLong(8))
                    insert.setLong(10, rows.getLong(9))
                    insert.setString(11, rows.getString(10))
                    insert.executeUpdate()
                }
            }
        }
    } finally {
        insert.close()
    }
    connection.replaceTable("agent_steps", "_new_agent_steps")
    connection.executeSql("CREATE INDEX agent_steps_agent_id_seq ON agent_steps (agent_id, seq)")
    connection.preserveSqliteSequence("agent_steps", oldSeq)
}

private fun migrateAgentMessagesToV5(connection: Connection) {
    connection.checkMillisInNanosRange("agent_messages", "at_ms")
    val oldSeq = connection.sqliteSequence("agent_messages")
    connection.executeSql(
        """
        CREATE TABLE _new_agent_messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            seq BIGINT NOT NULL,
            from_agent TEXT NOT NULL,
            to_agent TEXT NOT NULL,
            type TEXT NOT NULL,
            content TEXT NOT NULL,
            at_ns BIGINT NOT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_agent_messages (id, seq, from_agent, to_agent, type, content, at_ns)
        SELECT id, seq, from_agent, to_agent, type, content, at_ms * $NANOS_PER_MILLI
        FROM agent_messages
        """.trimIndent(),
    )
    connection.replaceTable("agent_messages", "_new_agent_messages")
    connection.executeSql("CREATE INDEX agent_messages_to_agent_seq ON agent_messages (to_agent, seq)")
    connection.executeSql("CREATE INDEX agent_messages_from_agent_type ON agent_messages (from_agent, type)")
    connection.preserveSqliteSequence("agent_messages", oldSeq)
}

private fun migrateBackgroundTasksToV5(connection: Connection) {
    connection.checkMillisInNanosRange("background_tasks", "started_at_ms")
    connection.checkMillisInNanosRange("background_tasks", "completed_at_ms")
    val oldSeq = connection.sqliteSequence("background_tasks")
    connection.executeSql(
        """
        CREATE TABLE _new_background_tasks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            completed_seq BIGINT NULL,
            agent_id TEXT NOT NULL,
            tool_name TEXT NOT NULL,
            intention TEXT NULL,
            status TEXT NOT NULL,
            started_at_ns BIGINT NOT NULL,
            completed_at_ns BIGINT NULL,
            final_summary TEXT NULL,
            output_path TEXT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_background_tasks (
            id, completed_seq, agent_id, tool_name, intention, status,
            started_at_ns, completed_at_ns, final_summary, output_path
        )
        SELECT id, completed_seq, agent_id, tool_name, intention, status,
               started_at_ms * $NANOS_PER_MILLI,
               CASE WHEN completed_at_ms IS NULL THEN NULL ELSE completed_at_ms * $NANOS_PER_MILLI END,
               final_summary, output_path
        FROM background_tasks
        """.trimIndent(),
    )
    connection.replaceTable("background_tasks", "_new_background_tasks")
    connection.executeSql("CREATE INDEX background_tasks_agent_id_status_id ON background_tasks (agent_id, status, id)")
    connection.executeSql("CREATE INDEX background_tasks_agent_id_completed_seq ON background_tasks (agent_id, completed_seq)")
    connection.preserveSqliteSequence("background_tasks", oldSeq)
}

private fun migrateAgentCompactionsToV5(connection: Connection) {
    connection.checkMillisInNanosRange("agent_compactions", "updated_at_ms")
    connection.executeSql(
        """
        CREATE TABLE _new_agent_compactions (
            agent_id VARCHAR(128) PRIMARY KEY,
            cutoff_seq BIGINT NOT NULL,
            summary TEXT NOT NULL,
            updated_at_ns BIGINT NOT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_agent_compactions (agent_id, cutoff_seq, summary, updated_at_ns)
        SELECT agent_id, cutoff_seq, summary, updated_at_ms * $NANOS_PER_MILLI
        FROM agent_compactions
        """.trimIndent(),
    )
    connection.replaceTable("agent_compactions", "_new_agent_compactions")
}

private fun migrateOneBotInboxToV5(connection: Connection) {
    connection.checkMillisInNanosRange("onebot_inbox", "received_at_ms")
    connection.checkMillisInNanosRange("onebot_inbox", "retry_at_ms")
    val oldSeq = connection.sqliteSequence("onebot_inbox")
    connection.executeSql(
        """
        CREATE TABLE _new_onebot_inbox (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            chat_id TEXT NOT NULL,
            received_at_ns BIGINT NOT NULL,
            raw TEXT NOT NULL,
            retry_at_ns BIGINT DEFAULT 0 NOT NULL,
            failures INT DEFAULT 0 NOT NULL,
            last_error TEXT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_onebot_inbox (id, chat_id, received_at_ns, raw, retry_at_ns, failures, last_error)
        SELECT id, chat_id, received_at_ms * $NANOS_PER_MILLI, raw, retry_at_ms * $NANOS_PER_MILLI, failures, last_error
        FROM onebot_inbox
        """.trimIndent(),
    )
    connection.replaceTable("onebot_inbox", "_new_onebot_inbox")
    connection.executeSql("CREATE INDEX onebot_inbox_chat_id_id ON onebot_inbox (chat_id, id)")
    connection.preserveSqliteSequence("onebot_inbox", oldSeq)
}

private fun migrateMediaDescriptionsToV5(connection: Connection) {
    connection.checkMillisInNanosRange("media_descriptions", "updated_at_ms")
    connection.executeSql(
        """
        CREATE TABLE _new_media_descriptions (
            id TEXT NOT NULL,
            detail TEXT NOT NULL,
            alt_text TEXT NOT NULL,
            sticker_set_name TEXT NULL,
            updated_at_ns BIGINT NOT NULL,
            PRIMARY KEY (id, detail)
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_media_descriptions (id, detail, alt_text, sticker_set_name, updated_at_ns)
        SELECT id, detail, alt_text, sticker_set_name, updated_at_ms * $NANOS_PER_MILLI
        FROM media_descriptions
        """.trimIndent(),
    )
    connection.replaceTable("media_descriptions", "_new_media_descriptions")
}

private fun migrateModelUsageToV5(connection: Connection) {
    connection.checkMillisInNanosRange("model_usage_hourly", "hour_start_ms")
    connection.executeSql(
        """
        CREATE TABLE _new_model_usage_hourly (
            chat_id TEXT NOT NULL,
            hour_start_ns BIGINT NOT NULL,
            model_key TEXT NOT NULL,
            calls BIGINT NOT NULL,
            input_tokens BIGINT NOT NULL,
            output_tokens BIGINT NOT NULL,
            cache_read_tokens BIGINT NOT NULL,
            cache_measured_input_tokens BIGINT NOT NULL,
            cache_measured_calls BIGINT NOT NULL,
            PRIMARY KEY (chat_id, hour_start_ns, model_key)
        )
        """.trimIndent(),
    )
    connection.executeSql(
        """
        INSERT INTO _new_model_usage_hourly (
            chat_id, hour_start_ns, model_key, calls, input_tokens, output_tokens,
            cache_read_tokens, cache_measured_input_tokens, cache_measured_calls
        )
        SELECT chat_id, hour_start_ms * $NANOS_PER_MILLI, model_key, calls, input_tokens, output_tokens,
               cache_read_tokens, cache_measured_input_tokens, cache_measured_calls
        FROM model_usage_hourly
        """.trimIndent(),
    )
    connection.replaceTable("model_usage_hourly", "_new_model_usage_hourly")
    connection.executeSql("CREATE INDEX model_usage_hourly_model_key_hour_start_ns ON model_usage_hourly (model_key, hour_start_ns)")
}

private fun Connection.replaceTable(oldTable: String, newTable: String) {
    executeSql("DROP TABLE $oldTable")
    executeSql("ALTER TABLE $newTable RENAME TO $oldTable")
}

private fun Connection.checkMillisInNanosRange(table: String, column: String) {
    val minSafe = Long.MIN_VALUE / NANOS_PER_MILLI
    val maxSafe = Long.MAX_VALUE / NANOS_PER_MILLI
    createStatement().use { statement ->
        statement.executeQuery(
            "SELECT COUNT(*) FROM $table WHERE $column IS NOT NULL AND ($column < $minSafe OR $column > $maxSafe)",
        ).use { result ->
            check(result.next())
            val outOfRange = result.getLong(1)
            check(outOfRange == 0L) {
                "Cannot convert $table.$column to nanoseconds: $outOfRange row(s) would overflow 64-bit integer"
            }
        }
    }
}

private fun PreparedStatement.setNullableString(index: Int, value: String?) {
    if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}

private fun PreparedStatement.setNullableBoolean(index: Int, value: Boolean?) {
    if (value == null) setNull(index, Types.INTEGER) else setInt(index, if (value) 1 else 0)
}
