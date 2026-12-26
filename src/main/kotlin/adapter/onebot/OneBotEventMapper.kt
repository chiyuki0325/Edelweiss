package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.chat.model.*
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

    fun user(data: JsonObject, fallbackId: String, selfId: String? = null): ChatUser =
        observeUser(data, fallbackId, selfId).first

    private fun observeUser(
        data: JsonObject,
        fallbackId: String,
        selfId: String? = null,
    ): Pair<ChatUser, SenderObservation> {
        val id = data.text("user_id") ?: fallbackId
        val role = when (data.text("role")?.trim()?.lowercase()) {
            "owner" -> "owner"
            "admin" -> "admin"
            else -> null
        }
        val tag = data.text("title")?.trim()?.takeIf { it.isNotEmpty() }
        val user = ChatUser(
            id = id,
            displayName = listOf("remark", "card", "nickname").firstNotNullOfOrNull { key ->
                data.text(key)?.takeIf { it.isNotBlank() }
            } ?: id,
            isBot = id == selfId,
            tag = tag,
            role = role,
        )
        val observation = SenderObservation(
            tag = if ("title" in data) Observed.Known(tag) else Observed.Unknown,
            role = if ("role" in data) Observed.Known(role) else Observed.Unknown,
        )
        return user to observation
    }

    private fun message(event: JsonObject): ChatEventPayload.Message {
        val senderData = event["sender"] as? JsonObject ?: JsonObject(emptyMap())
        val senderId = event.text("user_id") ?: senderData.requiredText("user_id")
        val content = mutableListOf<ChatContent>()
        val attachments = mutableListOf<ChatAttachment>()
        val segments = oneBotSegments(event.getValue("message"))
        // 转发段里的媒体也记外层消息的 message_id，fileRef 的形状因此统一。它们入站时的句柄照常能用；
        // 重解析消息只认顶层段，所以回退的第二步对它们不成立。
        val messageId = event.requiredText("message_id")
        appendSegments(segments, content, attachments, 0, messageId)
        promoteLeadingCommand(content)
        val isMyself = senderId == event.text("self_id")
        val (sender, senderObservation) = observeUser(senderData, senderId, event.text("self_id"))
        return ChatEventPayload.Message(
            messageId = messageId,
            content = content,
            attachments = attachments,
            sender = sender,
            replyToMessageId = segments.firstOrNull { it.type == "reply" }?.data?.text("id"),
            isMyself = isMyself,
            isSelfSent = isMyself && event.text("post_type") == "message_sent",
            senderObservation = senderObservation,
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
        messageId: String,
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
                    // 语音和视频段的 file 是 NapCat 的句柄 UUID，不是文件名；图片和文件段的 file 才是文件名。
                    val fileName = data.text("name")
                        ?: file?.takeUnless { segment.type == "record" || segment.type == "video" }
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
                        fileRef = fileRef(data, messageId),
                        fileName = fileName,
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
                                children, attachments, depth + 1, messageId,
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

    /**
     * 媒体段的下载坐标，地址、句柄、消息、大小四样各有用处，取字节时按顺序回退。
     *
     * `file` 是句柄，图片段用 `fileName` 当键，文件段用 `fileUuid` 和 `fileName` 各存一个键；
     * 语音和视频的段里 `file` 是每次解析新生成的随机 UUID。句柄表在 NapCat 进程内，5000 条、24 小时滑动过期、重启即失
     * （scratchpad/NapCatQQ/packages/napcat-common/src/file-uuid.ts:84、101、21-33）。
     * 重新解析同一条消息后，图片和文件的 `file` 不变，语音和视频会变（packages/napcat-onebot/api/msg.ts:130-141、174-175、504、521）。
     *
     * OneBot 的 `message_id` 是 `md5(msgId|chatType|peerUid)` 前 4 字节的哈希，反查表同样在进程内，5000 条、按插入顺序淘汰、
     * 重启即失（packages/napcat-common/src/message-unique.ts:97-108、16-29）。所以单靠它只能捞回 NapCat 没重启时的消息。
     *
     * `url` 是入站解析消息时当场签的地址，NT v2 图片带 rkey（有效期由服务端 ttl 决定，get_rkey 的示例是 3600 秒），
     * 非 NT v2 图片是按 md5 拼的不带令牌地址（packages/napcat-core/apis/file.ts:316-334、374-389）。
     * `fileSize` 是消息段里的 `file_size`，入站归档的体积上限也看它。
     */
    private fun fileRef(data: JsonObject, messageId: String): JsonObject? {
        val file = data.text("file")?.takeUnless { it.startsWith("base64://") }
        val url = data.text("url")
        val size = data.text("file_size")
        if (file == null && url == null) return null
        return buildJsonObject {
            file?.let { put("file", it) }
            url?.let { put("url", it) }
            put("messageId", messageId)
            size?.let { put("fileSize", it) }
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
            "group_ban" -> {
                val muted = when (event.text("sub_type")) {
                    "ban" -> true
                    "lift_ban" -> false
                    else -> return null
                }
                val member = participant("user_id").takeUnless { it.id == "0" }
                val duration = event.text("duration")?.toLongOrNull()?.takeIf { muted && member != null && it > 0 }
                ChatEventPayload.Service(
                    ChatServiceAction.MuteChanged(member, muted, duration),
                    event.text("operator_id")?.takeUnless { it == "0" }?.let { participant("operator_id") },
                )
            }
            "group_admin" -> {
                val role = when (event.text("sub_type")) {
                    "set" -> "admin"
                    "unset" -> "member"
                    else -> return null
                }
                ChatEventPayload.Service(ChatServiceAction.MemberRoleChanged(participant("user_id"), role))
            }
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
