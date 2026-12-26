package ink.chyk.edelweiss.adapter.qqbot

import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.Observed
import ink.chyk.edelweiss.chat.model.SenderObservation
import ink.chyk.edelweiss.chat.model.literal
import ink.chyk.edelweiss.chat.model.parseCommand
import java.util.Base64
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * 把 QQ 官方 Bot 的群聊 / 单聊事件转换为统一的聊天事件。
 *
 * 2026 版协议里群消息有两种入口：GROUP_AT_MESSAGE_CREATE 只推送 @机器人 的消息，
 * GROUP_MESSAGE_CREATE 在机器人开启“接收所有消息”后推送全量群消息。两者字段一致，
 * 区别只在是否带有 @机器人 这个触发语义。
 */
object QQBotEventMapper {
    private val logger = LoggerFactory.getLogger(javaClass)

    private val SPECIAL_TAG = Regex("""<@!?([A-Za-z0-9_-]+|all)>|<faceType=(\d+)[^>]*>""")
    private val FACE_ID = Regex("""faceId="([^"]*)"""")
    private val FACE_EXT = Regex("""ext="([^"]*)"""")

    private val GROUP_SERVICE_EVENTS = setOf(
        "GROUP_MEMBER_ADD", "GROUP_MEMBER_REMOVE", "GROUP_MEMBER_ROLE_CHANGE",
        "GROUP_ADD_ROBOT", "GROUP_DEL_ROBOT",
    )

    internal fun chatId(eventType: String, data: JsonObject): String? = when (eventType) {
        "C2C_MESSAGE_CREATE" -> (data["author"] as? JsonObject)?.let { author ->
            (author.text("user_openid") ?: author.text("id"))?.let { "qqbot:c2c:$it" }
        }
        in GROUP_SERVICE_EVENTS,
        "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> data.text("group_openid")?.let { "qqbot:group:$it" }
        else -> null
    }

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")
    private val VOICE_EXTENSIONS = setOf("silk", "amr", "mp3", "wav", "ogg", "m4a")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "avi", "mkv", "webm")

    fun map(
        eventType: String,
        data: JsonObject,
        receivedAt: Instant,
        selfUser: ChatUser?,
    ): ChatEvent? {
        val chatId = chatId(eventType, data) ?: return null
        if (eventType in GROUP_SERVICE_EVENTS) {
            fun participant(id: String) = selfUser?.takeIf { it.id == id } ?: ChatUser(id, id, false)
            val member = when (eventType) {
                "GROUP_ADD_ROBOT", "GROUP_DEL_ROBOT" -> selfUser
                else -> data.text("member_openid")?.takeIf { it.isNotBlank() }?.let(::participant)
            } ?: return null
            val action = when (eventType) {
                "GROUP_MEMBER_ADD", "GROUP_ADD_ROBOT" -> ChatServiceAction.MembersJoined(listOf(member))
                "GROUP_MEMBER_REMOVE", "GROUP_DEL_ROBOT" -> ChatServiceAction.MemberLeft(member)
                "GROUP_MEMBER_ROLE_CHANGE" ->
                    ChatServiceAction.MemberRoleChanged(member, data.text("member_role") ?: return null)
                else -> return null
            }
            val actor = data.text("op_member_openid")?.takeIf { it.isNotBlank() }?.let(::participant)
            val time = data.text("timestamp")?.toLongOrNull()?.let { Instant.fromEpochSeconds(it) } ?: receivedAt
            return ChatEvent(chatId, receivedAt, time, ChatEventPayload.Service(action, actor))
        }
        val event = try {
            qqBotJson.decodeFromJsonElement<QQBotMessageEvent>(data)
        } catch (error: Exception) {
            logger.warn("Failed to decode QQ Bot event {}: {}", eventType, error.message ?: error::class.simpleName)
            return null
        }

        val isGroup = eventType == "GROUP_AT_MESSAGE_CREATE" || eventType == "GROUP_MESSAGE_CREATE"
        val senderId = if (isGroup) {
            event.author.memberOpenid ?: event.author.id ?: event.author.userOpenid
        } else {
            event.author.userOpenid ?: event.author.id
        } ?: return null

        val displayName = if (isGroup) {
            listOfNotNull(event.author.memberNickname, event.author.username)
                .firstOrNull { it.isNotBlank() } ?: senderId
        } else {
            event.author.username?.takeIf { it.isNotBlank() } ?: senderId
        }
        val role = when (event.author.memberRole?.lowercase()) {
            "owner" -> "owner"
            "admin" -> "admin"
            else -> null
        }
        val sender = ChatUser(
            id = senderId,
            displayName = displayName,
            isBot = event.author.bot,
            username = event.author.username?.takeIf { it.isNotBlank() },
            role = role,
        )
        val observation = SenderObservation(
            tag = Observed.Unknown,
            role = if (event.author.memberRole != null) Observed.Known(role) else Observed.Unknown,
        )

        val content = parseContent(event, eventType, selfUser)
        val attachments = event.attachments.map { attachment ->
            ChatAttachment(
                type = attachmentType(attachment),
                mimeType = attachment.contentType?.trim()?.lowercase()?.takeIf { it.contains('/') },
                fileName = attachment.filename?.takeIf { it.isNotBlank() },
                width = attachment.width,
                height = attachment.height,
                altText = attachment.asrReferText?.takeIf { it.isNotBlank() },
                fileRef = fileRef(attachment, event.id),
            )
        }

        val isMyself = event.author.bot && selfUser?.let { self ->
            event.author.username?.equals(self.username, ignoreCase = false) == true ||
                event.author.id == self.id ||
                event.author.memberOpenid == self.id
        } == true

        val quote = event.msgElements.firstOrNull()?.content?.takeIf { it.isNotBlank() }
        val occurredAt = event.timestamp?.let { timestamp ->
            runCatching { Instant.parse(timestamp) }.getOrNull()
        } ?: receivedAt

        return ChatEvent(
            chatId = chatId,
            receivedAt = receivedAt,
            occurredAt = occurredAt,
            payload = ChatEventPayload.Message(
                messageId = event.id,
                content = content,
                sender = sender,
                attachments = attachments,
                replyQuoteText = quote,
                isMyself = isMyself,
                isSelfSent = false,
                isAssociatedChannelPost = false,
                senderObservation = observation,
            ),
        )
    }

    private fun parseContent(
        event: QQBotMessageEvent,
        eventType: String,
        selfUser: ChatUser?,
    ): List<ChatContent> {
        val content = mutableListOf<ChatContent>()
        val mentionsById = buildMap {
            for (mention in event.mentions) {
                mention.memberOpenid?.let { put(it, mention) }
                mention.id?.let { put(it, mention) }
            }
        }
        val source = event.content
        var offset = 0
        for (match in SPECIAL_TAG.findAll(source)) {
            if (match.range.first > offset) {
                appendText(content, source.substring(offset, match.range.first))
            }
            val mentionId = match.groupValues[1]
            if (mentionId.isNotEmpty()) {
                appendMention(content, mentionId, mentionsById[mentionId], selfUser)
            } else {
                val faceType = match.groupValues[2]
                val faceId = FACE_ID.find(match.value)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: faceType
                val faceText = FACE_EXT.find(match.value)?.groupValues?.get(1)
                    ?.let(::decodeFaceText)
                    ?: "[表情]"
                content += ChatContent.Face(faceId, faceText)
            }
            offset = match.range.last + 1
        }
        if (offset < source.length) appendText(content, source.substring(offset))

        promoteLeadingCommand(content, selfUser)
        if (eventType == "GROUP_AT_MESSAGE_CREATE") {
            // 群 @ 事件的 content 已经去掉了 @机器人 前缀；补一个 Mention 节点，
            // 让会话的触发判定知道这条消息是直接发给机器人的。
            val mention = ChatContent.Mention(
                listOf(ChatContent.Text("@${selfUser?.displayName ?: "机器人"}")),
                selfUser?.id,
            )
            val index = if (content.firstOrNull() is ChatContent.Command) 1 else 0
            content.add(index, mention)
        }
        return content
    }

    private fun appendText(content: MutableList<ChatContent>, text: String) {
        if (text.isEmpty()) return
        val previous = content.lastOrNull()
        if (previous is ChatContent.Text) {
            content[content.lastIndex] = ChatContent.Text(previous.text + text)
        } else {
            content += ChatContent.Text(text)
        }
    }

    private fun appendMention(
        content: MutableList<ChatContent>,
        mentionId: String,
        mention: QQBotMention?,
        selfUser: ChatUser?,
    ) {
        if (mentionId == "all") {
            content += ChatContent.Mention(listOf(ChatContent.Text("@全体成员")))
            return
        }
        val isSelf = mention?.isYou == true || mentionId == selfUser?.id
        val userId = if (isSelf) selfUser?.id else mentionId
        val name = if (isSelf) {
            selfUser?.displayName?.takeIf { it.isNotBlank() }
        } else {
            listOfNotNull(mention?.memberNickname, mention?.username)
                .firstOrNull { it.isNotBlank() }
        } ?: mentionId
        content += ChatContent.Mention(listOf(ChatContent.Text("@$name")), userId)
    }

    private fun promoteLeadingCommand(content: MutableList<ChatContent>, selfUser: ChatUser?) {
        val head = content.firstOrNull()
        if (head is ChatContent.Text) {
            val candidate = head.text.trimStart()
            val command = parseCommand(candidate) ?: return
            val rest = candidate.substring(command.literal.length)
            content[0] = command
            if (rest.isNotEmpty()) content.add(1, ChatContent.Text(rest))
            return
        }
        // 全量群消息里，用户可能先 @机器人 再输入命令，content 会以 Mention 开头。
        // 只把指向自己的提及挪到命令后面，其他用户的提及不动。
        val mention = head as? ChatContent.Mention ?: return
        if (selfUser?.id == null || mention.userId != selfUser.id) return
        val text = content.getOrNull(1) as? ChatContent.Text ?: return
        val candidate = text.text.trimStart()
        val command = parseCommand(candidate) ?: return
        val rest = candidate.substring(command.literal.length)
        content.removeAt(0)
        content[0] = command
        if (rest.isNotEmpty()) content.add(1, ChatContent.Text(rest))
        content.add(1, mention)
    }

    private fun decodeFaceText(encoded: String): String? = runCatching {
        val decoded = String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        val data = qqBotJson.parseToJsonElement(decoded).jsonObject
        data.text("text")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun attachmentType(attachment: QQBotAttachment): ChatAttachmentType {
        val contentType = attachment.contentType?.lowercase().orEmpty()
        val extension = attachment.filename
            ?.substringAfterLast('.', "")
            ?.lowercase()
            .orEmpty()
        return when {
            contentType.startsWith("image/gif") || extension == "gif" -> ChatAttachmentType.ANIMATION
            contentType.startsWith("image") || extension in IMAGE_EXTENSIONS -> ChatAttachmentType.PHOTO
            contentType == "voice" || contentType.startsWith("audio") || extension in VOICE_EXTENSIONS ->
                ChatAttachmentType.VOICE

            contentType.startsWith("video") || extension in VIDEO_EXTENSIONS -> ChatAttachmentType.VIDEO
            else -> ChatAttachmentType.DOCUMENT
        }
    }

    private fun fileRef(attachment: QQBotAttachment, messageId: String): JsonObject? {
        val url = attachment.url?.takeIf { it.isNotBlank() }
        val voiceWavUrl = attachment.voiceWavUrl?.takeIf { it.isNotBlank() }
        if (url == null && voiceWavUrl == null) return null
        return buildJsonObject {
            url?.let { put("url", it) }
            voiceWavUrl?.let { put("voiceWavUrl", it) }
            attachment.contentType?.takeIf { it.isNotBlank() }?.let { put("contentType", it) }
            attachment.filename?.takeIf { it.isNotBlank() }?.let { put("fileName", it) }
            attachment.size?.let { put("fileSize", it) }
            put("messageId", messageId)
        }
    }
}
