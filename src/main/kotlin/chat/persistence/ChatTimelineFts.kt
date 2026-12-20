package ink.chyk.edelweiss.chat.persistence

import java.sql.Connection
import java.sql.ResultSet
import java.util.Locale

/**
 * `chat_timeline.text` 的 FTS5 索引。
 *
 * 索引把每个 Unicode 码点转成 36 进制 ASCII token，用 `ascii` 分词器保存；大小写统一转成小写，
 * 标点、空白和 Emoji 也各自成为 token。`chat_key` 把群 ID 编成一个单独的 ASCII token，
 * 查询时先按群过滤，再匹配正文短语。索引表不保存原文，展示结果时从 `chat_timeline` 读取。
 */
object ChatTimelineFts {
    const val TABLE = "chat_timeline_fts"

    /** 把 [text] 的每个 Unicode 码点转成 36 进制 token，作为 FTS5 的分词输入。 */
    fun encode(text: String): String {
        if (text.isEmpty()) return ""
        val normalized = text.lowercase(Locale.ROOT)
        val encoded = StringBuilder(normalized.length * 3)
        var index = 0
        while (index < normalized.length) {
            val codePoint = normalized.codePointAt(index)
            if (encoded.isNotEmpty()) encoded.append(' ')
            encoded.append(codePoint.toString(36))
            index += Character.charCount(codePoint)
        }
        return encoded.toString()
    }

    /** 把用户输入的关键词编码成 FTS5 短语查询；空关键词返回空串。 */
    fun query(keyword: String): String {
        if (keyword.isEmpty()) return ""
        return "\"${encode(keyword)}\""
    }

    /** 把关键词和可选的当前群编成完整的 FTS5 查询表达式。 */
    fun matchQuery(keyword: String, chatId: String? = null): String {
        val textQuery = query(keyword)
        if (textQuery.isEmpty()) return ""
        return if (chatId == null) textQuery else "chat_key:${chatKey(chatId)} AND text:$textQuery"
    }

    /** 把群 ID 编成单个 ASCII token，用于 FTS5 的 `chat_key:` 过滤。 */
    private fun chatKey(chatId: String): String = buildString {
        append('g')
        for (byte in chatId.toByteArray(Charsets.UTF_8)) {
            append((byte.toInt() and 0xff).toString(16).padStart(2, '0'))
        }
    }

    /** 确保索引表存在；本次新建了表时返回 true。 */
    fun create(connection: Connection): Boolean {
        val exists = connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
        ).use { select ->
            select.setString(1, TABLE)
            select.executeQuery().use { it.next() }
        }
        if (exists) return false
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE VIRTUAL TABLE $TABLE USING fts5(chat_key, text, tokenize = 'ascii', content = '', contentless_delete = 1)",
            )
        }
        return true
    }

    /** 清空索引并从 `chat_timeline` 全量回填。调用方负责事务。 */
    fun rebuild(connection: Connection) {
        create(connection)
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM $TABLE")
        }
        connection.prepareStatement("SELECT seq, chat_id, text FROM chat_timeline WHERE text IS NOT NULL ORDER BY seq").use { select ->
            connection.prepareStatement("INSERT INTO $TABLE(rowid, chat_key, text) VALUES (?, ?, ?)").use { insert ->
                select.executeQuery().use { rows ->
                    while (rows.next()) {
                        val encoded = encode(rows.getString(3))
                        if (encoded.isEmpty()) continue
                        insert.setLong(1, rows.getLong(1))
                        insert.setString(2, chatKey(rows.getString(2)))
                        insert.setString(3, encoded)
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
    }

    /** 为一条时间线记录写入或更新索引；[text] 为空时只删除旧索引。 */
    fun upsert(connection: Connection, seq: Long, chatId: String, text: String?) {
        delete(connection, seq)
        if (text == null) return
        val encoded = encode(text)
        if (encoded.isEmpty()) return
        connection.prepareStatement("INSERT INTO $TABLE(rowid, chat_key, text) VALUES (?, ?, ?)").use { insert ->
            insert.setLong(1, seq)
            insert.setString(2, chatKey(chatId))
            insert.setString(3, encoded)
            insert.executeUpdate()
        }
    }

    /** 删除一条时间线记录的索引。 */
    fun delete(connection: Connection, seq: Long) {
        connection.prepareStatement("DELETE FROM $TABLE WHERE rowid = ?").use { delete ->
            delete.setLong(1, seq)
            delete.executeUpdate()
        }
    }

    /** 按关键词查询当前可见的聊天记录；结果按相关度排序。 */
    fun search(
        connection: Connection,
        keyword: String,
        chatId: String? = null,
        limit: Int = 20,
    ): List<SearchResult> {
        require(limit > 0) { "limit must be positive" }
        val match = matchQuery(keyword, chatId)
        if (match.isEmpty()) return emptyList()
        val sql = buildString {
            append(
                """
                SELECT t.seq, t.chat_id, t.kind, t.occurred_at_ns, t.sender_name, t.text,
                       bm25($TABLE) AS score
                FROM $TABLE
                JOIN chat_timeline t ON t.seq = $TABLE.rowid
                WHERE $TABLE MATCH ?
                """.trimIndent(),
            )
            if (chatId != null) append(" AND t.chat_id = ?")
            append(" ORDER BY score, t.seq DESC LIMIT ?")
        }
        connection.prepareStatement(sql).use { select ->
            var parameter = 1
            select.setString(parameter++, match)
            if (chatId != null) select.setString(parameter++, chatId)
            select.setInt(parameter, limit)
            select.executeQuery().use { rows ->
                return buildList {
                    while (rows.next()) add(rows.toSearchResult())
                }
            }
        }
    }

    private fun ResultSet.toSearchResult() = SearchResult(
        seq = getLong(1),
        chatId = getString(2),
        kind = getString(3),
        occurredAtNs = getLong(4),
        senderName = getString(5),
        text = getString(6),
        score = getDouble(7),
    )

    data class SearchResult(
        val seq: Long,
        val chatId: String,
        val kind: String,
        val occurredAtNs: Long,
        val senderName: String?,
        val text: String?,
        val score: Double,
    )
}
