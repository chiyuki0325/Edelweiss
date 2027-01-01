package ink.chyk.edelweiss.cli.migration

import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.chat.observation.ChatNode
import ink.chyk.edelweiss.chat.persistence.chatJson
import ink.chyk.edelweiss.database.instantFromEpochNanos
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal class LegacyChat(private val sql: Connection, private val chat: String) {
    private val ids = MessageIdMapper(chat, chat.startsWith("qqbot:"))
    private val projection = if (ids.usesShortIds) {
        val users = sql.query("SELECT user_id,id FROM chat_users WHERE chat_id=?", chat) {
            it.getString(1) to "u${it.getLong(2)}"
        }
        ChatItemProjection().withShortIds(users.toMap())
    } else ChatItemProjection()
    private val messages = sql.query("SELECT platform_message_id,id FROM chat_messages WHERE chat_id=?", chat) {
        it.getString(1) to it.getLong(2)
    }.toMap()
    private val seen = mutableMapOf<String, ChatUser>()
    private val titles = sql.query("SELECT current_title,compacted_title FROM old.chats WHERE chat_id=?", chat) {
        it.getString(1) to it.getString(2)
    }.single()

    fun meta() = projection.meta(chat, titles.second ?: titles.first)

    //region 附件版本

    // 观察前的编辑会折回原消息。附件版本由归档内容确定，接收时间只能辅助区分重复版本。
    private data class Version(val id: Long, val received: Long, val files: JsonArray)

    private val versions = sql.query("""
        SELECT message_id,id,received_at_ns,json_extract(payload,'$.attachments')
        FROM chat_events WHERE chat_id=? AND json_array_length(payload,'$.attachments')>0 ORDER BY id
    """, chat) {
        it.getString(1) to Version(it.getLong(2), it.getLong(3), chatJson.parseToJsonElement(it.getString(4)).jsonArray)
    }.groupBy({ it.first }, { it.second })

    //endregion

    //region 冻结的聊天记录

    fun project(row: ResultSet, afterCut: Boolean): ApplicationItem? {
        val node = decodeNode(row)
        if (afterCut) {
            val user = when (node) {
                is ChatNode.UserProfile -> node.user
                is ChatNode.UserUpdated -> node.currentUser
                else -> null
            }
            if (user != null) seen[user.id] = user
        }
        return projection.project(node, ids)
    }

    private fun decodeNode(row: ResultSet): ChatNode {
        val seq = row.getLong("seq")
        val kind = row.getString("kind")
        val ext = chatJson.parseToJsonElement(row.getString("ext")).jsonObject
        val messageId = row.getString("message_id")
        val reply = row.getString("reply_to_message_id")
        fun sender(part: JsonElement?) = row.getString("sender_id")?.let { id ->
            buildJsonObject {
                if (part is JsonObject) part.forEach { (key, value) -> put(key, value) }
                put("id", id)
                put("displayName", row.getString("sender_name"))
                put("username", row.getString("sender_username"))
                put("isBot", row.getBoolean("sender_is_bot"))
            }
        } ?: JsonNull

        val body = if (kind == "message") ext.getValue("message").jsonObject else ext
        val attachments = body["attachments"] as? JsonArray
        val version = if (attachments != null && attachments.any { it != JsonNull }) {
            val matches = versions[messageId].orEmpty().filter { it.files == attachments }
            checkNotNull(matches.firstOrNull { it.received == row.getLong("received_at_ns") } ?: matches.firstOrNull()) {
                "Missing attachment version at seq $seq"
            }.id
        } else null

        val data = buildJsonObject {
            ext.forEach { (key, value) -> put(key, value) }
            put("type", kind)
            put("eventId", seq)
            put("receivedAt", instantFromEpochNanos(row.getLong("received_at_ns")).toString())
            put("occurredAt", instantFromEpochNanos(row.getLong("occurred_at_ns")).toString())
            version?.let { put("contentEventId", it) }
            when (kind) {
                "message" -> {
                    putJsonObject("message") {
                        body.forEach { (key, value) -> put(key, value) }
                        put("messageId", messageId)
                        put("replyToMessageId", reply)
                        put("sender", sender(body["sender"]))
                    }
                    put("messageRowId", messages.getValue(messageId))
                    messages[reply]?.let { put("targetRowId", it) }
                }
                "message_edited", "message_deleted" -> {
                    put("messageId", messageId)
                    if (kind == "message_edited") put("sender", sender(ext["sender"]))
                    messages[messageId]?.let { put("targetRowId", it) }
                }
                "reaction" -> {
                    val reaction = ext.getValue("reaction").jsonObject
                    putJsonObject("reaction") {
                        reaction.forEach { (key, value) -> put(key, value) }
                        put("messageId", messageId)
                        put("sender", sender(reaction["sender"]))
                    }
                    messages[messageId]?.let { put("targetRowId", it) }
                }
                "service" -> {
                    val service = ext.getValue("service").jsonObject
                    putJsonObject("service") {
                        service.forEach { (key, value) -> put(key, value) }
                        put("actor", sender(service["actor"]))
                    }
                    val action = chatJson.decodeFromJsonElement<ChatServiceAction>(service.getValue("action"))
                    if (action is ChatServiceAction.MessagePinned) messages[action.messageId]?.let { put("targetRowId", it) }
                }
                "user_profile" -> put("user", sender(ext["user"]))
                "user_updated" -> put("currentUser", sender(ext["currentUser"]))
                else -> error("Unknown timeline kind $kind at seq $seq")
            }
        }
        return chatJson.decodeFromJsonElement<ChatNode>(data)
    }

    //endregion

    fun save(compaction: Long?) {
        sql.update("""
            INSERT INTO chat_observations(agent_id,chat_id,cursor,last_compaction_id,seen_users)
            SELECT ?,?,coalesce(max(id),0),?,? FROM chat_events WHERE chat_id=?
        """, "chat:$chat", chat, compaction, chatJson.encodeToString(seen), chat)
    }
}
