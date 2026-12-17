package ink.chyk.edelweiss.database

import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * 把引入 `clock` 表和全局 `seq` 之前的数据库迁移到当前结构。
 *
 * 迁移只做两件事：按旧的归并顺序给历史条目重新编号，并把压缩检查点里的旧游标换成序号。
 * 整个迁移在一个事务里完成，失败时数据库保持原样。
 */
internal object SchemaMigrator {
    private const val SCHEMA_VERSION = 1

    /** 需要按时间线顺序重新编号的表，以及判断它是否已经是新结构的列。 */
    private val timelineMarkers = mapOf(
        "chat_events" to "seq",
        "agent_steps" to "seq",
        "background_tasks" to "completed_seq",
        "agent_compactions" to "cutoff_seq",
    )

    /** 旧结构里这几张表的列；用来拒绝对不认识的结构做迁移。 */
    private val legacyColumns = mapOf(
        "chat_events" to setOf(
            "id", "chat_id", "message_id", "received_at_ms", "occurred_at_ms", "text", "payload",
        ),
        "agent_steps" to setOf(
            "id", "agent_id", "step_started_at_ms", "committed_at_ms", "status",
            "entries", "input_tokens", "output_tokens", "model_name",
        ),
        "background_tasks" to setOf(
            "id", "agent_id", "tool_name", "intention", "status", "started_at_ms",
            "completed_at_ms", "final_summary", "output_path",
        ),
        "agent_compactions" to setOf(
            "agent_id", "cutoff_at_ms", "cursors_json", "states_json", "summary", "updated_at_ms",
        ),
    )

    private val cursorKinds = setOf("chat_events", "agent_steps", "background_tasks")

    private data class LegacyCompaction(
        val agentId: String,
        val cursorsJson: String,
        val statesJson: String,
        val summary: String,
        val updatedAtMs: Long,
    )

    fun migrateIfNeeded(path: Path) {
        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            connection.autoCommit = false
            try {
                migrate(connection)
                connection.commit()
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            }
        }
    }

    private fun migrate(connection: Connection) {
        val version = connection.queryInt("PRAGMA user_version")
        check(version <= SCHEMA_VERSION) {
            "Database schema version $version is newer than supported $SCHEMA_VERSION"
        }
        if (version == SCHEMA_VERSION) return

        val tables = connection.tableNames()
        val present = timelineMarkers.keys.filter { it in tables }
        val legacy = present.filter { timelineMarkers.getValue(it) !in connection.columnNames(it) }
        val current = present - legacy.toSet()
        check(legacy.isEmpty() || current.isEmpty()) {
            "Database has a mix of legacy and current timeline tables: legacy=$legacy current=$current"
        }
        if (legacy.isEmpty()) {
            connection.execute("PRAGMA user_version = $SCHEMA_VERSION")
            return
        }
        check(present.size == timelineMarkers.size) {
            "Legacy database is missing timeline tables: ${timelineMarkers.keys - present.toSet()}"
        }
        for ((table, columns) in legacyColumns) {
            val actual = connection.columnNames(table)
            check(actual.containsAll(columns)) {
                "Unsupported legacy schema for $table: missing=${columns - actual}"
            }
        }

        migrateLegacy(connection)
        connection.execute("PRAGMA user_version = $SCHEMA_VERSION")
    }

    private fun migrateLegacy(connection: Connection) {
        val terminalWithoutCompletion = connection.queryLong(
            "SELECT COUNT(*) FROM background_tasks WHERE status <> 'RUNNING' AND completed_at_ms IS NULL",
        )
        check(terminalWithoutCompletion == 0L) {
            "Cannot migrate: $terminalWithoutCompletion terminal background task(s) have no completed_at_ms"
        }
        val oldSequences = listOf("chat_events", "agent_steps", "background_tasks")
            .associateWith { connection.sqliteSequence(it) }

        buildTimelineOrder(connection)
        copyChatEvents(connection)
        copyAgentSteps(connection)
        copyBackgroundTasks(connection)
        copyCompactions(connection)

        for ((oldTable, newTable) in listOf(
            "agent_compactions" to "_new_agent_compactions",
            "background_tasks" to "_new_background_tasks",
            "agent_steps" to "_new_agent_steps",
            "chat_events" to "_new_chat_events",
        )) {
            connection.execute("DROP TABLE $oldTable")
            connection.execute("ALTER TABLE $newTable RENAME TO $oldTable")
        }
        createIndexes(connection)
        for ((table, oldSeq) in oldSequences) {
            connection.preserveSqliteSequence(table, oldSeq)
        }
        initializeClock(connection)
    }

    private fun buildTimelineOrder(connection: Connection) {
        // 旧 AgentContext 按 (at, 来源下标) 归并：聊天事件在外部时间线里最靠前，后台任务完成通知其次，
        // 最后是 step journal。同一来源同一时刻再按旧记录 id 排，也就是旧查询的顺序。
        connection.execute(
            """
            CREATE TEMP TABLE _edelweiss_timeline_order (
                kind TEXT NOT NULL,
                id INTEGER NOT NULL,
                seq BIGINT NOT NULL,
                at_ms BIGINT NOT NULL,
                PRIMARY KEY (kind, id)
            )
            """.trimIndent(),
        )
        connection.execute(
            """
            INSERT INTO _edelweiss_timeline_order (kind, id, seq, at_ms)
            SELECT kind, id, ROW_NUMBER() OVER (ORDER BY at_ms, priority, id), at_ms
            FROM (
                SELECT 'chat_events' AS kind, id, received_at_ms AS at_ms, 0 AS priority FROM chat_events
                UNION ALL
                SELECT 'background_tasks', id, completed_at_ms, 1 FROM background_tasks
                    WHERE status <> 'RUNNING'
                UNION ALL
                SELECT 'agent_steps', id, step_started_at_ms, 2 FROM agent_steps
            )
            """.trimIndent(),
        )
    }

    private fun copyChatEvents(connection: Connection) {
        connection.execute(
            """
            CREATE TABLE _new_chat_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                seq BIGINT NOT NULL,
                chat_id TEXT NOT NULL,
                message_id TEXT NULL,
                received_at_ms BIGINT NOT NULL,
                occurred_at_ms BIGINT NOT NULL,
                text TEXT NULL,
                payload TEXT NOT NULL
            )
            """.trimIndent(),
        )
        connection.execute(
            """
            INSERT INTO _new_chat_events (id, seq, chat_id, message_id, received_at_ms, occurred_at_ms, text, payload)
            SELECT old.id, m.seq, old.chat_id, old.message_id, old.received_at_ms, old.occurred_at_ms,
                   old.text, old.payload
            FROM chat_events old
            JOIN _edelweiss_timeline_order m
                ON m.kind = 'chat_events' AND m.id = old.id
            """.trimIndent(),
        )
    }

    private fun copyAgentSteps(connection: Connection) {
        connection.execute(
            """
            CREATE TABLE _new_agent_steps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                seq BIGINT NOT NULL,
                agent_id TEXT NOT NULL,
                step_started_at_ms BIGINT NOT NULL,
                committed_at_ms BIGINT NULL,
                status TEXT NOT NULL,
                entries TEXT NOT NULL,
                input_tokens BIGINT NOT NULL,
                output_tokens BIGINT NOT NULL,
                model_name TEXT NOT NULL
            )
            """.trimIndent(),
        )
        connection.execute(
            """
            INSERT INTO _new_agent_steps (
                id, seq, agent_id, step_started_at_ms, committed_at_ms, status,
                entries, input_tokens, output_tokens, model_name
            )
            SELECT old.id, m.seq, old.agent_id, old.step_started_at_ms, old.committed_at_ms, old.status,
                   old.entries, old.input_tokens, old.output_tokens, old.model_name
            FROM agent_steps old
            JOIN _edelweiss_timeline_order m
                ON m.kind = 'agent_steps' AND m.id = old.id
            """.trimIndent(),
        )
    }

    private fun copyBackgroundTasks(connection: Connection) {
        connection.execute(
            """
            CREATE TABLE _new_background_tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                completed_seq BIGINT NULL,
                agent_id TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                intention TEXT NULL,
                status TEXT NOT NULL,
                started_at_ms BIGINT NOT NULL,
                completed_at_ms BIGINT NULL,
                final_summary TEXT NULL,
                output_path TEXT NULL
            )
            """.trimIndent(),
        )
        connection.execute(
            """
            INSERT INTO _new_background_tasks (
                id, completed_seq, agent_id, tool_name, intention, status,
                started_at_ms, completed_at_ms, final_summary, output_path
            )
            SELECT old.id, m.seq, old.agent_id, old.tool_name, old.intention, old.status,
                   old.started_at_ms, old.completed_at_ms, old.final_summary, old.output_path
            FROM background_tasks old
            LEFT JOIN _edelweiss_timeline_order m
                ON m.kind = 'background_tasks' AND m.id = old.id
            """.trimIndent(),
        )
    }

    private fun copyCompactions(connection: Connection) {
        val rows = connection.prepareStatement(
            "SELECT agent_id, cursors_json, states_json, summary, updated_at_ms FROM agent_compactions",
        ).use { statement ->
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) {
                        add(
                            LegacyCompaction(
                                agentId = result.getString(1),
                                cursorsJson = result.getString(2),
                                statesJson = result.getString(3),
                                summary = result.getString(4),
                                updatedAtMs = result.getLong(5),
                            ),
                        )
                    }
                }
            }
        }

        connection.execute(
            """
            CREATE TABLE _new_agent_compactions (
                agent_id VARCHAR(128) NOT NULL PRIMARY KEY,
                cutoff_seq BIGINT NOT NULL,
                cursors_json TEXT NOT NULL,
                states_json TEXT NOT NULL,
                summary TEXT NOT NULL,
                updated_at_ms BIGINT NOT NULL
            )
            """.trimIndent(),
        )

        val lookup = connection.prepareStatement(
            "SELECT seq, at_ms FROM _edelweiss_timeline_order WHERE kind = ? AND id = ?",
        )
        val insert = connection.prepareStatement(
            """
            INSERT INTO _new_agent_compactions (
                agent_id, cutoff_seq, cursors_json, states_json, summary, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        )
        try {
            for (row in rows) {
                val oldCursors = Json.parseToJsonElement(row.cursorsJson).jsonObject
                val newCursors = LinkedHashMap<String, JsonElement>()
                var cutoffSeq = 0L
                for ((kind, value) in oldCursors) {
                    check(kind in cursorKinds) {
                        "Unknown timeline key '$kind' in compaction checkpoint of ${row.agentId}"
                    }
                    val cursor = value.jsonObject
                    val atMs = cursor["atMs"]?.jsonPrimitive?.long
                        ?: error("Malformed compaction cursor for '$kind' in ${row.agentId}")
                    val id = cursor["id"]?.jsonPrimitive?.long
                        ?: error("Malformed compaction cursor for '$kind' in ${row.agentId}")

                    lookup.setString(1, kind)
                    lookup.setLong(2, id)
                    lookup.executeQuery().use { result ->
                        check(result.next()) {
                            "Compaction cursor for '$kind' id=$id in ${row.agentId} has no matching row"
                        }
                        val seq = result.getLong(1)
                        check(result.getLong(2) == atMs) {
                            "Compaction cursor for '$kind' id=$id in ${row.agentId} has timestamp $atMs, " +
                                "but the row is at ${result.getLong(2)}"
                        }
                        newCursors[kind] = buildJsonObject { put("seq", seq) }
                        cutoffSeq = maxOf(cutoffSeq, seq)
                    }
                }

                insert.setString(1, row.agentId)
                insert.setLong(2, cutoffSeq)
                insert.setString(3, JsonObject(newCursors).toString())
                insert.setString(4, row.statesJson)
                insert.setString(5, row.summary)
                insert.setLong(6, row.updatedAtMs)
                insert.executeUpdate()
            }
        } finally {
            lookup.close()
            insert.close()
        }
    }

    private fun createIndexes(connection: Connection) {
        connection.execute("CREATE INDEX chat_events_chat_id_seq ON chat_events (chat_id, seq)")
        connection.execute(
            "CREATE INDEX chat_events_chat_id_message_id ON chat_events (chat_id, message_id)",
        )
        connection.execute("CREATE INDEX agent_steps_agent_id_seq ON agent_steps (agent_id, seq)")
        connection.execute(
            "CREATE INDEX background_tasks_agent_id_status_id ON background_tasks (agent_id, status, id)",
        )
        connection.execute(
            "CREATE INDEX background_tasks_agent_id_completed_seq ON background_tasks (agent_id, completed_seq)",
        )
    }

    private fun initializeClock(connection: Connection) {
        connection.execute(
            """
            CREATE TABLE IF NOT EXISTS clock (
                id INT NOT NULL PRIMARY KEY,
                last_seq BIGINT NOT NULL,
                CONSTRAINT chk_clock_signed_integer_id CHECK (id BETWEEN -2147483648 AND 2147483647),
                CONSTRAINT clock_single_row CHECK (id = 1)
            )
            """.trimIndent(),
        )
        val maxSeq = connection.queryLong("SELECT COALESCE(MAX(seq), 0) FROM _edelweiss_timeline_order")
        connection.prepareStatement(
            """
            INSERT INTO clock (id, last_seq) VALUES (1, ?)
            ON CONFLICT(id) DO UPDATE SET last_seq = MAX(clock.last_seq, excluded.last_seq)
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, maxSeq)
            statement.executeUpdate()
        }
    }

    private fun Connection.execute(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.queryLong(sql: String): Long =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                check(result.next()) { "Query returned no row: $sql" }
                result.getLong(1)
            }
        }

    private fun Connection.queryInt(sql: String): Int =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                check(result.next()) { "Query returned no row: $sql" }
                result.getInt(1)
            }
        }

    private fun Connection.tableNames(): Set<String> =
        prepareStatement("SELECT name FROM sqlite_master WHERE type = 'table'").use { statement ->
            statement.executeQuery().use { result ->
                buildSet {
                    while (result.next()) add(result.getString(1))
                }
            }
        }

    private fun Connection.columnNames(table: String): Set<String> =
        createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { result ->
                buildSet {
                    while (result.next()) add(result.getString(2))
                }
            }
        }

    private fun Connection.sqliteSequence(table: String): Long? =
        prepareStatement("SELECT seq FROM sqlite_sequence WHERE name = ?").use { statement ->
            statement.setString(1, table)
            statement.executeQuery().use { result ->
                if (result.next()) result.getLong(1) else null
            }
        }

    private fun Connection.preserveSqliteSequence(table: String, minimum: Long?) {
        if (minimum == null) return
        val current = sqliteSequence(table)
        if (current == null) {
            prepareStatement("INSERT INTO sqlite_sequence (name, seq) VALUES (?, ?)").use { statement ->
                statement.setString(1, table)
                statement.setLong(2, minimum)
                statement.executeUpdate()
            }
        } else if (current < minimum) {
            prepareStatement("UPDATE sqlite_sequence SET seq = ? WHERE name = ?").use { statement ->
                statement.setLong(1, minimum)
                statement.setString(2, table)
                statement.executeUpdate()
            }
        }
    }
}
