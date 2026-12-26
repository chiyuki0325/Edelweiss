package ink.chyk.edelweiss.history

import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.persistence.ChatTimelineFts
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.Connection
import java.sql.SQLException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.sqlite.Function
import org.sqlite.ProgressHandler
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection
import org.sqlite.SQLiteLimits

class HistoryQueryTimeoutException(message: String) : Exception(message)
class HistoryQueryCancelledException(message: String) : CancellationException(message)

data class HistoryQueryResult(
    val columns: List<String>,
    val rows: List<List<JsonElement>>,
    val truncated: Boolean,
) {
    /** 渲染为 TSV：首行是列名，之后每行一条记录；NULL 写作 `\N`，值里的控制字符和反斜杠转义。 */
    fun toTsv(): String = buildString {
        append(columns.joinToString("\t") { escapeTsvText(it) }).append('\n')
        for (row in rows) {
            append(row.joinToString("\t") { escapeTsvValue(it) }).append('\n')
        }
        if (truncated) {
            append("# truncated: ${rows.size} rows returned\n")
        }
    }
}

private fun escapeTsvValue(value: JsonElement): String = when (value) {
    is JsonNull -> "\\N"
    is JsonPrimitive -> escapeTsvText(value.content)
    else -> escapeTsvText(value.toString())
}

private fun escapeTsvText(text: String): String = buildString(text.length) {
    for (char in text) {
        when (char) {
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(char)
        }
    }
}

/**
 * 某个持久化 agent 的长驻只读 SQLite 查询环境。
 *
 * 首次查询时创建只读连接、标量函数、两层临时视图和原生扩展，随后在 agent 关闭时释放。
 * 同一连接上的查询由 [mutex] 串行执行。
 */
class HistoryQueryEnvironment(
    databasePath: Path,
    private val agentId: String,
    private val chatId: String?,
    private val blockedUserIds: Collection<String>,
    private val zone: ZoneId,
    private val queryTimeout: Duration = 5.seconds,
    private val maxRows: Int = 1000,
) : AutoCloseable {
    init {
        require(maxRows > 0) { "maxRows must be positive" }
    }

    private val messageIds = chatId?.let(::MessageIdMapper)
    private val databasePath = databasePath.toAbsolutePath()
    private val mutex = Mutex()
    private val random = SecureRandom()
    private val stepJson = Json { ignoreUnknownKeys = true }
    private val entriesSerializer = ListSerializer(StepEntry.serializer())

    @Volatile
    private var closed = false

    private var connection: Connection? = null
    @Volatile
    private var sqliteConnection: SQLiteConnection? = null
    private var innerViewNames: Set<String> = emptySet()
    private var innerViewToOuter: Map<String, String> = emptyMap()

    suspend fun query(sql: String): HistoryQueryResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(!closed) { "History query environment is closed" }
            val connection = ensureConnection()
            check(!closed) { "History query environment is closed" }
            execute(connection, sql)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { sqliteConnection?.database?.interrupt() }
        runBlocking {
            mutex.withLock {
                runCatching { connection?.close() }
                connection = null
                sqliteConnection = null
            }
        }
    }

    private fun ensureConnection(): Connection {
        connection?.let { return it }
        val config = SQLiteConfig().apply {
            setReadOnly(true)
            setBusyTimeout(100)
        }
        val created = config.createConnection("jdbc:sqlite:$databasePath")
        try {
            val sqlite = created as SQLiteConnection
            applyLimits(sqlite)
            registerFunctions(created)
            val mappings = createViews(created)
            created.createStatement().use { it.execute("PRAGMA query_only = ON") }
            loadExtension(created, sqlite)
            configureExtension(created, mappings)
            connection = created
            sqliteConnection = sqlite
            return created
        } catch (error: Throwable) {
            runCatching { created.close() }
            throw error
        }
    }

    private fun applyLimits(sqlite: SQLiteConnection) {
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_LENGTH, 10_000_000)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_SQL_LENGTH, 100_000)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_COLUMN, 2_000)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_EXPR_DEPTH, 100)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_COMPOUND_SELECT, 100)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_VDBE_OP, 200_000)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_FUNCTION_ARG, 100)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0)
        sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_LIKE_PATTERN_LENGTH, 50_000)
    }

    private fun registerFunctions(connection: Connection) {
        if (messageIds != null && messageIds.usesSequence) {
            Function.create(connection, "_ed_message_id", object : Function() {
                override fun xFunc() {
                    if (value_type(0) == SQLITE_NULL) return result()
                    val seq = if (value_type(1) == SQLITE_NULL) null else value_long(1)
                    result(messageIds.modelVisibleId(value_text(0), seq))
                }
            }, 2)
        }
        Function.create(connection, "_ed_fmt_ns", object : Function() {
            override fun xFunc() {
                if (value_type(0) == SQLITE_NULL) {
                    result()
                    return
                }
                val ns = value_long(0)
                val seconds = Math.floorDiv(ns, 1_000_000_000L)
                val nanos = Math.floorMod(ns, 1_000_000_000L).toInt()
                val instant = java.time.Instant.ofEpochSecond(seconds, nanos.toLong())
                result(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(zone)))
            }
        })
        Function.create(connection, "_ed_fts_query", object : Function() {
            override fun xFunc() {
                if (value_type(0) == SQLITE_NULL) {
                    result()
                    return
                }
                val keyword = value_text(0)
                if (keyword.length > 100_000) {
                    error("keyword too long")
                    return
                }
                val chatId = if (value_type(1) == SQLITE_NULL) {
                    null
                } else {
                    value_text(1).takeIf { it.isNotEmpty() }
                }
                result(
                    if (chatId == null) {
                        ChatTimelineFts.query(keyword)
                    } else {
                        ChatTimelineFts.matchQuery(keyword, chatId)
                    },
                )
            }
        })
        Function.create(connection, "_ed_step_tools", object : Function() {
            override fun xFunc() {
                if (value_type(0) == SQLITE_NULL) {
                    result("[]")
                    return
                }
                val raw = value_text(0)
                result(stepToolsJson(raw))
            }
        })
    }

    private fun stepToolsJson(raw: String): String {
        val entries = stepJson.decodeFromString(entriesSerializer, raw)
        val results = HashMap<String, StepEntry.ToolResult>()
        for (entry in entries) {
            if (entry is StepEntry.ToolResult) results[entry.callId] = entry
        }
        val tools = buildJsonArray {
            for (entry in entries) {
                if (entry !is StepEntry.Assistant) continue
                for (content in entry.content) {
                    if (content !is LlmOutputContent.ToolCall) continue
                    val result = results[content.callId]
                    val texts = result?.content
                        ?.filterIsInstance<LlmInputContent.Text>()
                        ?.map { it.text }
                        .orEmpty()
                    val imageCount = result?.content?.count { it is LlmInputContent.Image } ?: 0
                    add(buildJsonObject {
                        put("call_id", content.callId)
                        put("name", content.name)
                        put("arguments", content.arguments)
                        put("result", texts.joinToString("\n"))
                        put("image_count", imageCount)
                    })
                }
            }
        }
        return tools.toString()
    }

    private data class ViewMapping(
        val outer: String,
        val inner: String,
        val physical: String,
    )

    private fun createViews(connection: Connection): List<ViewMapping> {
        val mappings = ArrayList<ViewMapping>()
        val currentChatId = chatId
        if (currentChatId != null) {
            val chatInner = randomName()
            val usersInner = randomName()
            mappings += ViewMapping("chat_timeline", chatInner, "chat_timeline")
            mappings += ViewMapping("chat_users", usersInner, "chat_users")
            executeDdl(connection, "CREATE TEMP VIEW \"$chatInner\" AS ${chatTimelineInnerSql(currentChatId)}")
            executeDdl(connection, "CREATE TEMP VIEW \"$usersInner\" AS ${chatUsersInnerSql(currentChatId)}")
            executeDdl(
                connection,
                """
                CREATE TEMP VIEW "chat_timeline" AS
                SELECT seq, kind, _ed_fmt_ns(occurred_at_ns) AS occurred_at,
                       occurred_at_ns / 1000000000 AS occurred_at_sec, message_id,
                       sender_id, sender_name, sender_username, sender_is_bot,
                       reply_to_message_id, text,
                       CASE
                         WHEN kind = 'message' THEN (SELECT count(*) FROM json_each(ext, '$.message.attachments') WHERE type <> 'null')
                         WHEN kind = 'message_edited' THEN (SELECT count(*) FROM json_each(ext, '$.attachments') WHERE type <> 'null')
                         ELSE NULL
                       END AS attachment_count,
                       CASE WHEN kind = 'message' AND json_extract(ext, '$.deletedAt') IS NOT NULL THEN 1 ELSE 0 END AS is_deleted,
                       ext
                FROM temp."$chatInner"
                """.trimIndent(),
            )
            executeDdl(
                connection,
                """
                CREATE TEMP VIEW "chat_users" AS
                SELECT user_id, display_name, username, is_bot, tag, role
                FROM temp."$usersInner"
                """.trimIndent(),
            )
        }

        val basisColumn = if (currentChatId == null) "" else "json_extract(metadata, '$.task_basis') AS task_basis,"
        val stepsInner = randomName()
        val messagesInner = randomName()
        val tasksInner = randomName()
        mappings += ViewMapping("agent_steps", stepsInner, "agent_steps")
        mappings += ViewMapping("agent_messages", messagesInner, "agent_messages")
        mappings += ViewMapping("background_tasks", tasksInner, "background_tasks")
        executeDdl(
            connection,
            "CREATE TEMP VIEW \"$stepsInner\" AS SELECT seq, step_started_at_ns, committed_at_ns, model_name, text, entries " +
                "FROM main.agent_steps WHERE agent_id = ${sqlLiteral(agentId)} AND status = 'COMPLETED'",
        )
        executeDdl(
            connection,
            "CREATE TEMP VIEW \"$messagesInner\" AS SELECT seq, from_agent, type, metadata, content, at_ns " +
                "FROM main.agent_messages WHERE to_agent = ${sqlLiteral(agentId)}",
        )
        executeDdl(
            connection,
            "CREATE TEMP VIEW \"$tasksInner\" AS SELECT id, completed_seq, tool_name, metadata, status, " +
                "started_at_ns, completed_at_ns, final_summary, output_path " +
                "FROM main.background_tasks WHERE agent_id = ${sqlLiteral(agentId)} AND completed_seq IS NOT NULL",
        )
        executeDdl(
            connection,
            """
            CREATE TEMP VIEW "agent_steps" AS
            SELECT seq, _ed_fmt_ns(step_started_at_ns) AS started_at,
                   step_started_at_ns / 1000000000 AS started_at_sec,
                   _ed_fmt_ns(committed_at_ns) AS committed_at,
                   model_name, text, _ed_step_tools(entries) AS tool_calls
            FROM temp."$stepsInner"
            """.trimIndent(),
        )
        executeDdl(
            connection,
            """
            CREATE TEMP VIEW "agent_messages" AS
            SELECT seq, from_agent, type, $basisColumn
                   content, _ed_fmt_ns(at_ns) AS at,
                   at_ns / 1000000000 AS at_sec
            FROM temp."$messagesInner"
            """.trimIndent(),
        )
        executeDdl(
            connection,
            """
            CREATE TEMP VIEW "background_tasks" AS
            SELECT id, completed_seq AS seq, tool_name,
                   json_extract(metadata, '$.original_motivation') AS original_motivation,
                   $basisColumn
                   json_extract(metadata, '$.intention') AS intention, status,
                   _ed_fmt_ns(started_at_ns) AS started_at,
                   _ed_fmt_ns(completed_at_ns) AS completed_at,
                   completed_at_ns / 1000000000 AS completed_at_sec,
                   final_summary, output_path
            FROM temp."$tasksInner"
            """.trimIndent(),
        )
        innerViewToOuter = mappings.associate { it.inner to it.outer }
        innerViewNames = innerViewToOuter.keys
        return mappings
    }

    private fun chatTimelineInnerSql(chatId: String): String {
        val short = messageIds?.usesSequence == true
        fun visibleId(column: String): String {
            if (!short) return column
            val original = """
                (SELECT o.seq FROM main.chat_timeline o
                 WHERE o.chat_id = main.chat_timeline.chat_id
                   AND o.message_id = main.chat_timeline.$column
                   AND o.kind IN ('message', 'blocked_message') AND o.seq < main.chat_timeline.seq
                 ORDER BY o.seq DESC LIMIT 1)
            """.trimIndent()
            val seq = if (column == "message_id") {
                "CASE WHEN kind IN ('message', 'blocked_message') THEN seq ELSE $original END"
            } else original
            return "CASE WHEN $column IS NOT NULL THEN _ed_message_id($column, $seq) END AS $column"
        }
        return "SELECT seq, kind, occurred_at_ns, ${visibleId("message_id")}, sender_id, sender_name, " +
            "sender_username, sender_is_bot, ${visibleId("reply_to_message_id")}, text, ext FROM main.chat_timeline " +
            "WHERE ${chatTimelineFilter(chatId)}"
    }

    private fun chatTimelineFilter(chatId: String): String {
        val base = "chat_id = ${sqlLiteral(chatId)}"
        if (blockedUserIds.isEmpty()) return base
        val blocked = blockedUserIds.joinToString(", ") { sqlLiteral(it) }
        val originalSender = "SELECT o.sender_id FROM main.chat_timeline o " +
            "WHERE o.chat_id = main.chat_timeline.chat_id AND o.message_id = main.chat_timeline.message_id " +
            "AND o.kind = 'message' ORDER BY o.seq DESC LIMIT 1"
        return "$base AND (" +
            "kind NOT IN ('message', 'message_edited', 'reaction', 'user_profile', 'user_updated') " +
            "OR (kind != 'message_edited' AND sender_id IS NULL) " +
            "OR (sender_id IS NOT NULL AND sender_id NOT IN ($blocked)) " +
            "OR (kind = 'message_edited' AND sender_id IS NULL AND COALESCE(($originalSender), '') NOT IN ($blocked)))"
    }

    private fun chatUsersInnerSql(chatId: String): String {
        val base = "SELECT user_id, display_name, username, is_bot, tag, role FROM main.chat_users " +
            "WHERE chat_id = ${sqlLiteral(chatId)}"
        if (blockedUserIds.isEmpty()) return base
        val blocked = blockedUserIds.joinToString(", ") { sqlLiteral(it) }
        return "$base AND user_id NOT IN ($blocked)"
    }

    private fun randomName(): String = "ed_" + ByteArray(16)
        .also(random::nextBytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun loadExtension(connection: Connection, sqlite: SQLiteConnection) {
        val path = NativeSqliteExtension.libraryPath()
        sqlite.database.enable_load_extension(true)
        try {
            connection.prepareStatement("SELECT load_extension(?, ?)").use { statement ->
                statement.setString(1, path.toString())
                statement.setString(2, "sqlite3_edelweiss_init")
                statement.executeQuery().use { it.next() }
            }
        } finally {
            sqlite.database.enable_load_extension(false)
        }
    }

    private fun configureExtension(connection: Connection, mappings: List<ViewMapping>) {
        val config = mappings.joinToString("\n") { "${it.outer}|${it.inner}|${it.physical}" }
        connection.prepareStatement("SELECT ed_configure(?, ?, ?)").use { statement ->
            statement.setString(1, config)
            statement.setInt(2, if (chatId != null) 1 else 0)
            statement.setString(3, chatId ?: "")
            statement.executeQuery().use { it.next() }
        }
    }

    private suspend fun execute(connection: Connection, sql: String): HistoryQueryResult {
        ensureSingleStatement(sql)
        rejectInnerViewNames(sql)
        val deadline = System.nanoTime() + queryTimeout.inWholeNanoseconds
        val sqlite = connection as SQLiteConnection
        val database = sqlite.database
        val job = currentCoroutineContext()[Job]
        val cancellation = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { database.interrupt() }
        }
        ProgressHandler.setHandler(connection, 1_000, object : ProgressHandler() {
            override fun progress(): Int {
                if (job?.isCancelled == true || System.nanoTime() >= deadline) {
                    runCatching { database.interrupt() }
                    return 1
                }
                return 0
            }
        })
        try {
            connection.prepareStatement(sql).use { statement ->
                statement.executeQuery().use { rows ->
                    val meta = rows.metaData
                    val columns = (1..meta.columnCount).map { meta.getColumnLabel(it) }
                    val resultRows = ArrayList<List<JsonElement>>()
                    var truncated = false
                    while (rows.next()) {
                        if (job?.isCancelled == true) {
                            throw HistoryQueryCancelledException("Query cancelled")
                        }
                        if (resultRows.size >= maxRows) {
                            truncated = true
                            break
                        }
                        resultRows += (1..meta.columnCount).map { toJson(rows.getObject(it)) }
                    }
                    return HistoryQueryResult(columns, resultRows, truncated)
                }
            }
        } catch (error: SQLException) {
            if (job?.isCancelled == true) {
                throw HistoryQueryCancelledException("Query cancelled")
            }
            if (System.nanoTime() >= deadline) {
                throw HistoryQueryTimeoutException("Query timed out after ${queryTimeout.inWholeMilliseconds} ms")
            }
            throw SQLException(
                sanitizeError(error.message ?: "SQL error"),
                error.sqlState,
                error.errorCode,
            )
        } finally {
            runCatching { ProgressHandler.clearHandler(connection) }
            cancellation?.dispose()
        }
    }

    private fun rejectInnerViewNames(sql: String) {
        for (inner in innerViewNames) {
            if (sql.contains(inner, ignoreCase = true)) {
                throw SQLException("Access denied")
            }
        }
    }

    private fun sanitizeError(message: String): String {
        var sanitized = message
        for ((inner, outer) in innerViewToOuter) {
            sanitized = sanitized.replace(inner, outer, ignoreCase = true)
        }
        return sanitized
    }

    /** 只接受一条 SQL；分号、字符串和注释按 SQLite 的写法扫描。 */
    private fun ensureSingleStatement(sql: String) {
        var index = 0
        var ended = false
        var single = false
        var double = false
        var backtick = false
        var bracket = false
        var lineComment = false
        var blockComment = false
        fun next(offset: Int): Char = if (index + offset < sql.length) sql[index + offset] else '\u0000'
        while (index < sql.length) {
            val current = sql[index]
            val following = next(1)
            if (lineComment) {
                if (current == '\n') lineComment = false
                index++
                continue
            }
            if (blockComment) {
                if (current == '*' && following == '/') {
                    blockComment = false
                    index += 2
                } else {
                    index++
                }
                continue
            }
            if (single) {
                if (current == '\'') {
                    if (following == '\'') index += 2 else {
                        single = false
                        index++
                    }
                } else {
                    index++
                }
                continue
            }
            if (double) {
                if (current == '"') {
                    if (following == '"') index += 2 else {
                        double = false
                        index++
                    }
                } else {
                    index++
                }
                continue
            }
            if (backtick) {
                if (current == '`') {
                    if (following == '`') index += 2 else {
                        backtick = false
                        index++
                    }
                } else {
                    index++
                }
                continue
            }
            if (bracket) {
                if (current == ']') bracket = false
                index++
                continue
            }
            if (ended) {
                if (current.isWhitespace()) {
                    index++
                    continue
                }
                if (current == '-' && following == '-') {
                    lineComment = true
                    index += 2
                    continue
                }
                if (current == '/' && following == '*') {
                    blockComment = true
                    index += 2
                    continue
                }
                throw SQLException("Only one SQL statement is allowed")
            }
            when {
                current == '\'' -> single = true
                current == '"' -> double = true
                current == '`' -> backtick = true
                current == '[' -> bracket = true
                current == '-' && following == '-' -> {
                    lineComment = true
                    index += 2
                    continue
                }
                current == '/' && following == '*' -> {
                    blockComment = true
                    index += 2
                    continue
                }
                current == ';' -> ended = true
            }
            index++
        }
        if (single || double || backtick || bracket || blockComment) {
            throw SQLException("Unterminated SQL literal or comment")
        }
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is ByteArray -> JsonPrimitive(Base64.getEncoder().encodeToString(value))
        else -> JsonPrimitive(value.toString())
    }

    private fun executeDdl(connection: Connection, sql: String) {
        connection.createStatement().use { it.executeUpdate(sql) }
    }

    private fun sqlLiteral(value: String): String = "'${value.replace("'", "''")}'"

    private companion object {
        const val SQLITE_NULL = 5
    }
}
