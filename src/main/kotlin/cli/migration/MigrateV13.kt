package ink.chyk.edelweiss.cli.migration

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.chatJson
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.openDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database

fun main(args: Array<String>) = runBlocking {
    require(args.size == 2) { "Usage: migrateV13 --args='snapshot.db new.db'" }
    val source = Path.of(args[0]).toRealPath()
    val output = Path.of(args[1]).toAbsolutePath()
    require(!Files.exists(output)) { "Output already exists" }
    require(!Files.exists(Path.of("$source-wal"))) { "Use a standalone SQLite backup without WAL" }
    val dir = Files.createTempDirectory(output.parent, ".migration-")
    try {
        val file = dir.resolve("session.db")
        val database = openDatabase(file.toString())
        val histories = DriverManager.getConnection("jdbc:sqlite:$file").use { sql ->
            sql.prepareStatement("ATTACH DATABASE ? AS old").use {
                it.setString(1, "${source.toUri()}?mode=ro&immutable=1")
                it.execute()
            }
            sql.preflight()
            sql.replayArchive(database)
            sql.copyTables()
            sql.migrateSessions(database)
        }
        val reopened = openDatabase(file.toString())
        histories.forEach { it.verify(reopened) }
        DriverManager.getConnection("jdbc:sqlite:$file").use { sql ->
            check(sql.query("PRAGMA integrity_check") { it.getString(1) } == listOf("ok"))
            check(sql.query("PRAGMA foreign_key_check") { 1 }.isEmpty())
            check(sql.query("PRAGMA wal_checkpoint(TRUNCATE)") { it.getInt(1) }.single() == 0)
        }
        Files.move(file, output)
        println("Migrated ${histories.size} agents, ${histories.sumOf { it.size }} items to $output")
    } finally {
        dir.toFile().deleteRecursively()
    }
}

internal fun <T> Connection.query(sql: String, vararg params: Any?, read: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        params.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
    }

internal fun Connection.update(sql: String, vararg params: Any?) = prepareStatement(sql).use { statement ->
    params.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
    statement.executeUpdate()
}

private fun Connection.preflight() {
    check(query("PRAGMA old.user_version") { it.getInt(1) }.single() == 13) { "Expected v13" }
    check(query("PRAGMA main.user_version") { it.getInt(1) }.single() == 17)
    check(query("PRAGMA old.integrity_check") { it.getString(1) } == listOf("ok"))
    for ((table, condition) in mapOf(
        "agent_steps" to "status <> 'COMPLETED'",
        "agent_runs" to "ended_at_ns IS NULL",
        "model_requests" to "ended_at_ns IS NULL",
        "background_tasks" to "completed_seq IS NULL OR completed_at_ns IS NULL",
        "agent_progress" to "read_up_to_seq IS NOT handled_up_to_seq",
        "onebot_inbox" to "1",
    )) {
        check(query("SELECT 1 FROM old.$table WHERE $condition LIMIT 1") { 1 }.isEmpty()) {
            "Unfinished work in $table"
        }
    }
    check(query("""
        SELECT 'chat:'||chat_id FROM old.chat_events
        EXCEPT SELECT agent_id FROM old.agent_progress
    """) { 1 }.isEmpty()) { "Chat archive without observation progress" }
    val pending = query("""
        WITH events(agent_id,seq) AS (
            SELECT 'chat:'||chat_id,seq FROM old.chat_timeline
            UNION ALL SELECT to_agent,seq FROM old.agent_messages
            UNION ALL SELECT agent_id,seq FROM old.runtime_events
            UNION ALL SELECT agent_id,completed_seq FROM old.background_tasks
        )
        SELECT seq FROM events LEFT JOIN old.agent_progress USING(agent_id)
        WHERE read_up_to_seq IS NULL OR seq > read_up_to_seq LIMIT 1
    """) { it.getLong(1) }
    check(pending.isEmpty()) { "Unobserved event at seq ${pending.first()}" }
    for (table in listOf("agent_steps", "agent_compactions")) {
        check(query("SELECT agent_id FROM old.$table EXCEPT SELECT agent_id FROM old.agent_progress") { 1 }.isEmpty())
    }
}

//region 聊天归档和索引

private suspend fun Connection.replayArchive(database: Database) {
    createStatement().use { statement ->
        statement.executeQuery("SELECT * FROM old.chat_events ORDER BY id").use { rows ->
            ChatEventRepository(database).write {
                while (rows.next()) {
                    val event = ChatEvent(
                        rows.getString("chat_id"),
                        instantFromEpochNanos(rows.getLong("received_at_ns")),
                        instantFromEpochNanos(rows.getLong("occurred_at_ns")),
                        chatJson.decodeFromString<ChatEventPayload>(rows.getString("payload")),
                    )
                    check(archive(event).eventId == rows.getLong("id")) { "Non-contiguous chat_events IDs" }
                }
            }
        }
    }
    update("UPDATE chat_events AS e SET payload=o.payload FROM old.chat_events o WHERE e.id=o.id")
    val updatedUsers = update("""
        UPDATE chat_users AS u SET display_name=o.display_name, username=o.username,
            is_bot=o.is_bot, tag=o.tag, role=o.role
        FROM old.chat_users o WHERE u.chat_id=o.chat_id AND u.user_id=o.user_id
    """)
    check(updatedUsers == query("SELECT count(*) FROM old.chat_users") { it.getInt(1) }.single())

    // QQ Bot 历史中的 m123 仍须指向旧时间线第 123 条。只有编辑的消息没有原序号。
    update("UPDATE chat_messages SET id=-id")
    update("""
        UPDATE chat_messages AS m SET id=t.seq FROM old.chat_timeline t
        WHERE t.kind='message' AND t.chat_id=m.chat_id AND t.message_id=m.platform_message_id
    """)
    check(query("SELECT 1 FROM chat_messages WHERE id<0 AND original_event_id IS NOT NULL LIMIT 1") { 1 }.isEmpty())
    update("UPDATE chat_messages SET id=(SELECT max(last_seq) FROM old.clock)-id WHERE id<0")
    update("UPDATE sqlite_sequence SET seq=(SELECT max(id) FROM chat_messages) WHERE name='chat_messages'")
}

//endregion

private fun Connection.copyTables() {
    for (table in listOf(
        "chats", "agent_runs", "agent_errors", "model_requests", "media_descriptions",
        "telegram_instantview_images", "background_tasks", "agent_messages", "runtime_events",
    )) {
        val columns = query("PRAGMA main.table_info($table)") { it.getString("name") }.joinToString()
        update("INSERT INTO main.$table ($columns) SELECT $columns FROM old.$table")
    }
    update("""
        INSERT INTO background_task_completions(task_id,at_ns)
        SELECT id,completed_at_ns FROM old.background_tasks ORDER BY completed_seq
    """)
    update("""
        INSERT INTO observation_cursors(agent_id,source,cursor)
        SELECT agent_id,'runtime',max(id) FROM runtime_events GROUP BY agent_id
        UNION ALL SELECT to_agent,'mailbox',max(id) FROM agent_messages GROUP BY to_agent
        UNION ALL SELECT b.agent_id,'background',max(c.id)
        FROM background_task_completions c JOIN background_tasks b ON b.id=c.task_id GROUP BY b.agent_id
    """)
}
