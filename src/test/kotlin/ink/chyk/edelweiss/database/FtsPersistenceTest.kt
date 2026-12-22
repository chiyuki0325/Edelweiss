package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatTimelineFts
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class FtsPersistenceTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `FTS encoding uses base36 ASCII tokens and wraps keywords as phrases`() {
        assertEquals("2p 2q 2r", ChatTimelineFts.encode("ABC"))
        assertEquals("\"2r 17 17\"", ChatTimelineFts.query("C++"))
        assertEquals("", ChatTimelineFts.query(""))
    }

    @Test
    fun `chat timeline FTS follows inserts updates deletes and edited versions`(): Unit = runBlocking {
        val path = tempDir.resolve("fts.db").toString()
        val db = openDatabase(path)
        val repo = ChatEventRepository(db)
        val time = Instant.parse("2026-12-19T12:34:56.123456789Z")
        val alice = ChatUser("u1", "Alice", isBot = false)

        fun message(seq: Long, id: String, text: String) = ChatNode.Message(
            seq = seq,
            receivedAt = time,
            occurredAt = time,
            message = ChatEventPayload.Message(
                messageId = id,
                content = listOf(ChatContent.Text(text)),
                sender = alice,
            ),
        )

        repo.write {
            apply(
                "chat:1",
                ChatMutation(
                    appended = listOf(
                        message(1L, "m1", "明天去北京"),
                        message(2L, "m2", "SQLite 搜索 C++ 🤔 DeepSeek"),
                    ),
                ),
                stableTitle = null,
            )
            apply(
                "chat:2",
                ChatMutation(appended = listOf(message(10L, "m10", "明天去北京"))),
                stableTitle = null,
            )
        }

        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            assertEquals(listOf(1L), ChatTimelineFts.search(connection, "北京", "chat:1").map { it.seq })
            assertEquals(listOf(10L), ChatTimelineFts.search(connection, "北京", "chat:2").map { it.seq })
            assertEquals(listOf(2L), ChatTimelineFts.search(connection, "sqlite", "chat:1").map { it.seq })
            assertEquals(listOf(2L), ChatTimelineFts.search(connection, "搜索", "chat:1").map { it.seq })
            assertEquals(listOf(2L), ChatTimelineFts.search(connection, "C++", "chat:1").map { it.seq })
            assertEquals(listOf(2L), ChatTimelineFts.search(connection, "seek", "chat:1").map { it.seq })
            assertEquals(listOf(2L), ChatTimelineFts.search(connection, "🤔", "chat:1").map { it.seq })
            assertTrue(ChatTimelineFts.search(connection, "C#", "chat:1").isEmpty())
            assertTrue(ChatTimelineFts.search(connection, "上海", "chat:1").isEmpty())
        }

        repo.write {
            apply(
                "chat:1",
                ChatMutation(
                    replaced = listOf(message(1L, "m1", "明天去上海")),
                    appended = listOf(
                        ChatNode.MessageEdited(
                            seq = 3L,
                            receivedAt = time,
                            occurredAt = time,
                            messageId = "m1",
                            content = listOf(ChatContent.Text("明天去杭州")),
                            attachments = emptyList(),
                            sender = alice,
                        ),
                        ChatNode.MessageDeleted(4L, time, time, "m2"),
                    ),
                ),
                stableTitle = null,
            )
        }

        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            assertTrue(ChatTimelineFts.search(connection, "北京", "chat:1").isEmpty())
            assertEquals(listOf(1L), ChatTimelineFts.search(connection, "上海", "chat:1").map { it.seq })
            assertEquals(listOf(3L), ChatTimelineFts.search(connection, "杭州", "chat:1").map { it.seq })
            assertEquals(0L, countFtsRows(connection, 4L))
        }

        repo.write {
            apply("chat:1", ChatMutation(removed = listOf(1L)), stableTitle = null)
        }
        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            assertTrue(ChatTimelineFts.search(connection, "上海", "chat:1").isEmpty())
            assertEquals(0L, countFtsRows(connection, 1L))
        }
    }

    @Test
    fun `v5 database migrates to v6 and backfills chat timeline FTS`(): Unit = runBlocking {
        val path = tempDir.resolve("v5_to_v6.db").toString()
        val db = openDatabase(path)
        val repo = ChatEventRepository(db)
        val time = Instant.parse("2026-12-19T12:00:00.000000123Z")
        val node = ChatNode.Message(
            seq = 1L,
            receivedAt = time,
            occurredAt = time,
            message = ChatEventPayload.Message(
                messageId = "m1",
                content = listOf(ChatContent.Text("存量消息搜索")),
                sender = ChatUser("u1", "Alice", isBot = false),
            ),
        )
        repo.write {
            apply("chat:1", ChatMutation(appended = listOf(node)), stableTitle = null)
        }

        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            connection.createStatement().use { it.executeUpdate("DROP TABLE ${ChatTimelineFts.TABLE}") }
            connection.createStatement().use { it.executeUpdate("PRAGMA user_version = 5") }
        }

        openDatabase(path)
        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            assertEquals(listOf(1L), ChatTimelineFts.search(connection, "存量消息", "chat:1").map { it.seq })
            connection.createStatement().executeQuery("PRAGMA user_version").use { rows ->
                assertTrue(rows.next())
                assertEquals(SchemaMigrator.SCHEMA_VERSION, rows.getInt(1))
            }
        }
    }

    @Test
    fun `opening a v6 database recreates a missing FTS table from chat timeline`(): Unit = runBlocking {
        val path = tempDir.resolve("missing_fts.db").toString()
        val db = openDatabase(path)
        val repo = ChatEventRepository(db)
        val time = Instant.parse("2026-12-19T12:00:00.000000123Z")
        val node = ChatNode.Message(
            seq = 1L,
            receivedAt = time,
            occurredAt = time,
            message = ChatEventPayload.Message(
                messageId = "m1",
                content = listOf(ChatContent.Text("重建索引")),
                sender = ChatUser("u1", "Alice", isBot = false),
            ),
        )
        repo.write {
            apply("chat:1", ChatMutation(appended = listOf(node)), stableTitle = null)
        }

        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            connection.createStatement().use { it.executeUpdate("DROP TABLE ${ChatTimelineFts.TABLE}") }
        }

        openDatabase(path)
        DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
            assertEquals(listOf(1L), ChatTimelineFts.search(connection, "重建", "chat:1").map { it.seq })
        }
    }

    private fun countFtsRows(connection: java.sql.Connection, seq: Long): Long =
        connection.prepareStatement("SELECT COUNT(*) FROM ${ChatTimelineFts.TABLE} WHERE rowid = ?").use { select ->
            select.setLong(1, seq)
            select.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
}
