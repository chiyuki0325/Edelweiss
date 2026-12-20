package ink.chyk.edelweiss.chat.migration

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.persistence.kind
import ink.chyk.edelweiss.chat.persistence.messageIdOrNull
import ink.chyk.edelweiss.chat.persistence.relatedId
import ink.chyk.edelweiss.chat.persistence.searchableText
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.ChatProjector
import ink.chyk.edelweiss.chat.timeline.ChatTimeline
import java.sql.Connection
import java.sql.Types
import kotlin.time.Instant
import kotlinx.serialization.json.Json

/**
 * 供 v2 -> v3 迁移使用的旧聊天投影回放。
 *
 * 直接按 v3 表结构写库，与当前版本的仓储实现解耦，保证旧库可以连续升级到最新结构。
 */
internal fun restoreLegacyChats(
    connection: Connection,
    chatIds: List<String>,
    cutoffs: Map<String, Long>,
    appendOnly: Set<String>,
) {
    val writer = V3ChatHistoryWriter(connection)
    for (id in chatIds) {
        migrateChat(connection, writer, id, cutoffs["chat:$id"] ?: 0, id in appendOnly)
    }
}

private fun migrateChat(
    db: Connection,
    writer: V3ChatHistoryWriter,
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
                val change = ChatProjector { seq }.project(event, timeline, if (appendOnly) Long.MAX_VALUE else 0L)
                // 旧记录只有一个位置，留给原消息，不给派生的用户资料/变更记录重新编号。
                val mutation = change.copy(
                    appended = change.appended.filterNot { it is ChatNode.UserProfile || it is ChatNode.UserUpdated },
                )
                writer.apply(chatId, mutation, timeline.compactedTitle)
                timeline.apply(mutation)
            }
        }
    }
    writer.saveTitle(chatId, timeline.titleAt(cutoff))
}

private class V3ChatHistoryWriter(
    private val connection: Connection,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun apply(chatId: String, mutation: ChatMutation, stableTitle: String?) {
        if (mutation.removed.isNotEmpty()) {
            connection.prepareStatement("DELETE FROM chat_timeline WHERE seq = ?").use { delete ->
                for (seq in mutation.removed) {
                    delete.setLong(1, seq)
                    check(delete.executeUpdate() == 1) { "Cannot delete legacy timeline node seq=$seq" }
                }
            }
        }
        if (mutation.replaced.isNotEmpty()) {
            connection.prepareStatement("UPDATE chat_timeline SET text = ?, payload = ? WHERE seq = ?").use { update ->
                for (node in mutation.replaced) {
                    val searchable = node.searchableText()
                    if (searchable == null) update.setNull(1, Types.VARCHAR) else update.setString(1, searchable)
                    update.setString(2, json.encodeToString<ChatNode>(node))
                    update.setLong(3, node.seq)
                    check(update.executeUpdate() == 1) { "Cannot replace legacy timeline node seq=${node.seq}" }
                }
            }
        }
        if (mutation.appended.isNotEmpty()) {
            connection.prepareStatement(
                """
                INSERT INTO chat_timeline (
                    seq, chat_id, message_id, kind, received_at_ms, occurred_at_ms, text, payload
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { insert ->
                for (node in mutation.appended) {
                    insert.setLong(1, node.seq)
                    insert.setString(2, chatId)
                    val related = node.relatedId
                    if (related == null) insert.setNull(3, Types.VARCHAR) else insert.setString(3, related)
                    insert.setString(4, node.kind)
                    insert.setLong(5, node.receivedAt.toEpochMilliseconds())
                    insert.setLong(6, node.occurredAt.toEpochMilliseconds())
                    val searchable = node.searchableText()
                    if (searchable == null) insert.setNull(7, Types.VARCHAR) else insert.setString(7, searchable)
                    insert.setString(8, json.encodeToString<ChatNode>(node))
                    insert.executeUpdate()
                }
            }
        }
        mutation.user?.let { user ->
            connection.prepareStatement(
                """
                INSERT INTO chat_users (chat_id, user_id, display_name, username, is_bot)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(chat_id, user_id) DO UPDATE SET
                    display_name = excluded.display_name,
                    username = excluded.username,
                    is_bot = excluded.is_bot
                """.trimIndent(),
            ).use { upsert ->
                upsert.setString(1, chatId)
                upsert.setString(2, user.id)
                upsert.setString(3, user.displayName)
                if (user.username == null) upsert.setNull(4, Types.VARCHAR) else upsert.setString(4, user.username)
                upsert.setInt(5, if (user.isBot) 1 else 0)
                upsert.executeUpdate()
            }
        }
        mutation.title?.let { title ->
            connection.prepareStatement(
                "UPDATE chats SET current_title = ?, compacted_title = ? WHERE chat_id = ?",
            ).use { update ->
                update.setString(1, title)
                update.setString(2, stableTitle ?: title)
                update.setString(3, chatId)
                update.executeUpdate()
            }
        }
    }

    fun saveTitle(chatId: String, title: String?) {
        connection.prepareStatement("UPDATE chats SET compacted_title = ? WHERE chat_id = ?").use { update ->
            if (title == null) update.setNull(1, Types.VARCHAR) else update.setString(1, title)
            update.setString(2, chatId)
            update.executeUpdate()
        }
    }
}
