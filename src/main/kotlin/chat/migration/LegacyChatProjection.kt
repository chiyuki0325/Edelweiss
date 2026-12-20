package ink.chyk.edelweiss.chat.migration

import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.messageIdOrNull
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.ChatProjector
import ink.chyk.edelweiss.chat.timeline.ChatTimeline
import java.sql.Connection
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.Database

internal fun restoreLegacyChats(
    connection: Connection,
    database: Database,
    chatIds: List<String>,
    cutoffs: Map<String, Long>,
    appendOnly: Set<String>,
) {
    val repo = ChatEventRepository(database)
    for (id in chatIds) {
        migrateChat(connection, repo, id, cutoffs["chat:$id"] ?: 0, id in appendOnly)
    }
}

private fun migrateChat(
    db: Connection,
    repo: ChatEventRepository,
    chatId: String,
    cutoff: Long,
    appendOnly: Boolean,
) {
    // 复用数据库迁移已开启的事务，旧事件沿用原有的序号。
    val write = repo.Write()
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
                write.apply(chatId, mutation, timeline.compactedTitle)
                timeline.apply(mutation)
            }
        }
    }
    repo.saveTitle(chatId, timeline.titleAt(cutoff))
}
