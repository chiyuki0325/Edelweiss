package ink.chyk.edelweiss.chat.observation

import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatForwardInfo
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val CHAT_ITEM = "chat_item"

/** 在观察时确定名字、时间和引用等可见信息。每个结果独立写入 Session。 */
internal class ChatItemProjection(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val nicknameOverride: Map<String, String> = emptyMap(),
    private val shortIds: Map<String, String>? = null,
) {
    private val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX").withZone(zone)

    fun withShortIds(ids: Map<String, String>) = ChatItemProjection(zone, nicknameOverride, ids)

    fun meta(chatId: String, title: String?) = item("meta") {
        put("chat_id", chatId)
        title.nonBlank()?.let { put("chat_name", it) }
        put("timezone", zone.id)
    }

    //region 消息和用户

    fun project(node: ChatNode, ids: MessageIdMapper): ApplicationItem? {
        fun target(id: String) = ids.modelVisibleId(id, node.targetRowId)
        val at = node.occurredAt
        val time = timestamp.format(java.time.Instant.ofEpochSecond(at.epochSeconds, at.nanosecondsOfSecond.toLong()))
        return when (node) {
            is ChatNode.Message -> {
                val message = node.message
                if (message.isSelfSent) return null
                item("message") {
                    put("id", ids.modelVisibleId(message.messageId, node.messageRowId))
                    message.sender?.let { put("sender", sender(it)) }
                    if (message.isMyself) put("myself", true)
                    put("time", time)
                    message.forwardInfo?.let { put("forwarded_from", forwardSource(it)) }
                    if (node.deletedAt != null) {
                        put("deleted", true)
                        return@item
                    }
                    message.replyToMessageId?.let {
                        put("reply_to", reply(target(it), node.replyTarget, message.replyQuoteText))
                    }
                    putBody(projectBody(message.content, message.attachments, node.contentEventId, nicknameOverride))
                }
            }
            is ChatNode.MessageEdited -> item("message_edited") {
                put("id", target(node.messageId))
                node.sender?.let { put("sender", sender(it)) }
                put("time", time)
                putBody(projectBody(node.content, node.attachments, node.contentEventId, nicknameOverride))
            }
            is ChatNode.MessageDeleted -> item("message_deleted") {
                put("id", target(node.messageId))
                put("time", time)
            }
            is ChatNode.BlockedMessage -> item("message") {
                put("id", ids.modelVisibleId(node.messageId, node.messageRowId))
                put("time", time)
                put("deleted", true)
            }
            is ChatNode.Reaction -> item("reaction_added") {
                val reaction = node.reaction
                put("time", time)
                put("message_id", target(reaction.messageId))
                put("emoji", reaction.emoji)
                if (reaction.count > 1) put("count", reaction.count)
                reaction.sender?.let { put("sender", sender(it)) }
            }
            is ChatNode.Service -> service(node, time, ::target)
            is ChatNode.UserProfile -> item("user_profile") {
                put("uid", uid(node.user))
                for ((key, value) in fields(node.user)) value?.let { put(key, it) }
                put("time", time)
            }
            is ChatNode.UserUpdated -> {
                val changes = fields(node.previousUser).zip(fields(node.currentUser)).filter { it.first != it.second }
                if (changes.isEmpty()) return null
                item("user_updated") {
                    put("uid", uid(node.currentUser))
                    put("time", time)
                    for ((before, after) in changes) {
                        before.second?.let { put("from_${before.first}", it) }
                        after.second?.let { put("to_${after.first}", it) }
                    }
                }
            }
        }
    }

    private fun reply(id: String, snapshot: MessageSnapshot?, quote: String?): JsonObject = buildJsonObject {
        put("id", id)
        if (snapshot == null) return@buildJsonObject
        snapshot.sender?.let { put("sender", sender(it)) }
        val preview = if (!quote.isNullOrEmpty()) {
            put("quoted", true)
            quote
        } else {
            previewText(snapshot.content, nicknameOverride)
        }
        val end = preview.offsetByCodePoints(0, minOf(100, preview.codePointCount(0, preview.length)))
        if (preview.isNotEmpty()) put("text", if (end == preview.length) preview else preview.take(end) + "…")
    }

    private fun uid(user: ChatUser) = shortIds?.getValue(user.id) ?: user.id

    private fun name(user: ChatUser) = nicknameOverride[user.id]
        ?: user.displayName.takeUnless { it.isBlank() || it == user.id }
        ?: user.username.nonBlank() ?: uid(user)

    private fun fields(user: ChatUser) = user.profileFields(name(user)).attributes()

    private fun sender(user: ChatUser): String {
        val name = name(user)
        val identity = user.username.nonBlank()?.let { "@$it" } ?: uid(user)
        return if (name == identity) name else "$name ($identity)"
    }

    private fun forwardSource(info: ChatForwardInfo): String {
        val user = info.sender
        if (user != null) {
            if (shortIds == null) return sender(user)
            nicknameOverride[user.id]?.let { return it }
            user.displayName.takeUnless { it.isBlank() || it == user.id }?.let { return it }
        }
        info.senderName?.let { return it }
        if (shortIds != null) return "unknown"
        return info.fromUserId?.let { "user:$it" } ?: info.fromChatId?.let { "chat:$it" } ?: "unknown"
    }

    //endregion

    //region 服务事件

    private fun service(node: ChatNode.Service, time: String, target: (String) -> String): ApplicationItem {
        fun event(type: String, body: JsonObjectBuilder.() -> Unit = {}) = item(type) {
            put("time", time)
            node.service.actor?.let { put("actor", sender(it)) }
            body()
        }
        return when (val action = node.service.action) {
            is ChatServiceAction.MembersJoined -> event("members_joined") {
                put("members", action.members.joinToString(", ", transform = ::sender))
            }
            is ChatServiceAction.MemberLeft -> event("member_left") { put("member", sender(action.member)) }
            is ChatServiceAction.MuteChanged -> {
                val scope = if (action.member == null) "chat" else "member"
                val change = if (action.muted) "muted" else "unmuted"
                event("${scope}_$change") {
                    action.member?.let { put("member", sender(it)) }
                    action.durationSeconds?.let { put("duration_seconds", it) }
                }
            }
            is ChatServiceAction.MemberRoleChanged -> event("member_role_changed") {
                put("member", sender(action.member))
                put("role", action.role)
            }
            is ChatServiceAction.ChatRenamed -> event("chat_renamed") { put("to", action.newTitle) }
            ChatServiceAction.ChatPhotoChanged -> event("chat_photo_changed")
            ChatServiceAction.ChatPhotoDeleted -> event("chat_photo_deleted")
            is ChatServiceAction.MessagePinned -> event("message_pinned") {
                put("message_id", target(action.messageId))
                node.pinnedMessage?.let { message ->
                    val content = message.content.filterNot { it is ChatContent.LinkPreview }
                    putBody(projectBody(content, emptyList(), null, nicknameOverride))
                }
            }
        }
    }

    //endregion

    private fun item(type: String, body: JsonObjectBuilder.() -> Unit) =
        ApplicationItem(CHAT_ITEM, buildJsonObject {
            put("type", type)
            body()
        }.toString())
}

/** 压缩切点以后的改名仍在原文中。群名只使用本次覆盖范围内最后一次改名，时区沿用原 meta。 */
internal fun chatSummaryPrefix(covered: List<Item>): List<Item> {
    var meta: JsonObject? = null
    var title: String? = null
    for (item in covered) {
        if (item !is ApplicationItem || item.type != CHAT_ITEM) continue
        val data = Json.parseToJsonElement(item.raw).jsonObject
        when (data.getValue("type").jsonPrimitive.content) {
            "meta" -> {
                meta = data
                title = data["chat_name"]?.jsonPrimitive?.content
            }
            "chat_renamed" -> title = data.getValue("to").jsonPrimitive.content
        }
    }
    val original = meta ?: return emptyList()
    val updated = buildJsonObject {
        original.forEach { (key, value) -> if (key != "chat_name") put(key, value) }
        if (!title.isNullOrBlank()) put("chat_name", title)
    }
    return listOf(ApplicationItem(CHAT_ITEM, updated.toString()))
}
