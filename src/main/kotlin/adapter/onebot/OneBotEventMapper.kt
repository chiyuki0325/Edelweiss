package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.models.*
import kotlinx.serialization.json.*
import kotlin.time.Instant

object OneBotEventMapper {
    fun chatId(event: JsonObject): String? = when {
        event.text("message_type") == "private" ->
            (if (event.text("user_id") == event.text("self_id")) event.text("target_id") else event.text("user_id"))
                ?.let { "onebot:private:$it" }
        event.text("group_id") != null -> "onebot:${event.requiredText("group_id")}"
        event.text("notice_type") in setOf("friend_recall", "recall") ->
            event.text("user_id")?.let { "onebot:private:$it" }
        else -> null
    }

    fun map(event: JsonObject, receivedAt: Instant): ChatEvent? {
        val chatId = chatId(event) ?: return null
        val occurredAt = event.text("time")?.toLongOrNull()
            ?.let { Instant.fromEpochSeconds(it) } ?: receivedAt
        val payload = when (event.text("post_type")) {
            "message", "message_sent" -> message(event)
            "notice" -> notice(event) ?: return null
            else -> return null
        }
        return ChatEvent(chatId, receivedAt, occurredAt, payload)
    }

    fun user(data: JsonObject, fallbackId: String, selfId: String? = null): ChatUser {
        val id = data.text("user_id") ?: fallbackId
        return ChatUser(
            id = id,
            displayName = listOf("remark", "card", "nickname").firstNotNullOfOrNull { key ->
                data.text(key)?.takeIf { it.isNotBlank() }
            } ?: id,
            isBot = id == selfId,
        )
    }

    private fun message(event: JsonObject): ChatEventPayload.Message {
        val senderData = event["sender"] as? JsonObject ?: JsonObject(emptyMap())
        val senderId = event.text("user_id") ?: senderData.requiredText("user_id")
        val content = mutableListOf<ChatContent>()
        val attachments = mutableListOf<ChatAttachment>()
        val segments = oneBotSegments(event.getValue("message"))
        appendSegments(segments, content, attachments, 0)
        promoteLeadingCommand(content)
        val isMyself = senderId == event.text("self_id")
        return ChatEventPayload.Message(
            messageId = event.requiredText("message_id"),
            content = content,
            attachments = attachments,
            sender = user(senderData, senderId, event.text("self_id")),
            replyToMessageId = segments.firstOrNull { it.type == "reply" }?.data?.text("id"),
            isMyself = isMyself,
            isSelfSent = isMyself && event.text("post_type") == "message_sent",
        )
    }

    /** 首个文本段以 `/name` 开头时，把它换成命令节点，剩余文本照常留在命令后面。 */
    private fun promoteLeadingCommand(content: MutableList<ChatContent>) {
        val head = content.firstOrNull() as? ChatContent.Text ?: return
        val command = parseCommand(head.text) ?: return
        val rest = head.text.substring(command.literal.length)
        content[0] = command
        if (rest.isNotEmpty()) content.add(1, ChatContent.Text(rest))
    }

    private fun appendSegments(
        segments: List<OneBotSegment>,
        content: MutableList<ChatContent>,
        attachments: MutableList<ChatAttachment>,
        depth: Int,
    ) {
        for (segment in segments) {
            val data = segment.data
            when (segment.type) {
                "text" -> content += ChatContent.Text(data.requiredText("text"))
                "at" -> {
                    val id = data.requiredText("qq")
                    if (id == "all") content += ChatContent.Mention(listOf(ChatContent.Text("@全体成员")))
                    else content += ChatContent.Mention(
                        listOf(ChatContent.Text("@${data.text("name") ?: id}")), id,
                    )
                }
                "face" -> {
                    val id = data.requiredText("id")
                    content += ChatContent.Face(
                        id, QqFaces.describe(id) ?: data.text("text") ?: "[QQ表情:$id]",
                    )
                }
                "reply" -> Unit
                "image", "record", "video", "file" -> {
                    val file = data.text("file")?.takeUnless { it.startsWith("base64://") }
                    val type = when (segment.type) {
                        "record" -> ChatAttachmentType.VOICE
                        "video" -> ChatAttachmentType.VIDEO
                        "file" -> ChatAttachmentType.DOCUMENT
                        else -> if (data.text("emoji_id") != null || data.text("emoji_pack_id") != null ||
                            data.text("sub_type")?.let { it != "0" } == true
                        ) ChatAttachmentType.STICKER else ChatAttachmentType.PHOTO
                    }
                    attachments += ChatAttachment(
                        type = type,
                        fileRef = data.text("file_id") ?: file ?: data.text("url"),
                        fileName = data.text("name") ?: file,
                        mimeType = data.text("mime_type"),
                        width = data.text("width")?.toIntOrNull(),
                        height = data.text("height")?.toIntOrNull(),
                        stickerSetId = data.text("emoji_pack_id"),
                    )
                }
                "json" -> {
                    val raw = data.requiredText("data")
                    val card = runCatching { oneBotJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                    val news = if (card?.text("app") == "com.tencent.structmsg")
                        (card["meta"] as? JsonObject)?.get("news") as? JsonObject else null
                    val url = news?.text("jumpUrl")?.takeIf { it.isNotBlank() }
                    if (url == null) content += ChatContent.Rich(raw)
                    else {
                        content += ChatContent.Link(url, listOf(ChatContent.Text(news.text("title") ?: url)))
                        content += ChatContent.LinkPreview(
                            url, siteName = news.text("tag"), title = news.text("title"), description = news.text("desc"),
                        )
                    }
                }
                "forward" -> {
                    val messages = data["content"] as? JsonArray
                    if (messages == null || depth >= 4) {
                        content += ChatContent.Rich(oneBotJson.encodeToString(segment))
                    } else {
                        content += ChatContent.Forward(messages.map { entry ->
                            val forwarded = entry.jsonObject
                            val sender = forwarded["sender"] as? JsonObject ?: JsonObject(emptyMap())
                            val source = forwarded["raw"] as? JsonObject
                            val children = mutableListOf<ChatContent>()
                            appendSegments(
                                oneBotSegments(forwarded["message"] ?: forwarded.getValue("content")),
                                children, attachments, depth + 1,
                            )
                            ChatForwardedMessage(
                                senderName = listOf(
                                    source?.text("sendRemarkName"), source?.text("sendMemberName"), sender.text("card"),
                                    source?.text("sendNickName"), sender.text("nickname"), forwarded.text("nickname"),
                                ).firstOrNull { !it.isNullOrBlank() } ?: "unknown",
                                senderId = sender.text("user_id") ?: forwarded.text("user_id"),
                                content = children,
                            )
                        })
                    }
                }
                else -> content += ChatContent.Rich(oneBotJson.encodeToString(segment))
            }
        }
    }

    private fun notice(event: JsonObject): ChatEventPayload? {
        val selfId = event.text("self_id")
        fun participant(key: String): ChatUser {
            val id = event.requiredText(key)
            return ChatUser(id, id, id == selfId)
        }
        return when (event.text("notice_type")) {
            "group_recall", "friend_recall", "recall" ->
                ChatEventPayload.Delete(event.requiredText("message_id"))
            "group_increase" -> ChatEventPayload.Service(
                ChatServiceAction.MembersJoined(listOf(participant("user_id"))),
                event.text("operator_id")?.let { participant("operator_id") },
            )
            "group_decrease" -> ChatEventPayload.Service(
                ChatServiceAction.MemberLeft(participant("user_id")),
                event.text("operator_id")?.let { participant("operator_id") },
            )
            else -> null
        }
    }
}
