package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.chat.model.*
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

object TelegramEventMapper {
    fun message(message: TelegramMessage, receivedAt: Instant, edited: Boolean = false): ChatEvent {
        val content = content(message.text, message.entities) + listOfNotNull(message.linkPreview)
        val attachments = message.attachments.map { attachment ->
            ChatAttachment(
                type = attachment.type,
                mimeType = attachment.mimeType,
                fileName = attachment.fileName,
                width = attachment.width,
                height = attachment.height,
                duration = attachment.duration?.seconds,
                stickerSetId = attachment.stickerSetId,
                stickerSetName = attachment.stickerSetName,
                fallbackEmoji = attachment.fallbackEmoji,
                hasSpoiler = attachment.hasSpoiler,
                // 桥接端按消息取媒体：先试 Bot fileId，再回退 userbot。
                fileRef = buildJsonObject {
                    put("chatId", message.chatId)
                    put("messageId", message.messageId)
                    attachment.mediaKey?.let { put("mediaKey", it) }
                    attachment.fileSize?.let { put("fileSize", it) }
                },
            )
        }
        val observedSender = message.sender?.let(::observeSender)
        val payload = when {
            edited -> ChatEventPayload.Edit(
                message.messageId, content, attachments, observedSender?.first, observedSender?.second,
            )
            message.service != null -> ChatEventPayload.Service(message.service, observedSender?.first)
            else -> ChatEventPayload.Message(
                messageId = message.messageId,
                content = content,
                sender = observedSender?.first,
                attachments = attachments,
                replyToMessageId = message.replyToMessageId,
                replyQuoteText = message.replyQuoteText,
                forwardInfo = message.forwardInfo?.let {
                    ChatForwardInfo(
                        fromUserId = it.fromUserId,
                        fromChatId = it.fromChatId?.let { chatId -> "telegram:$chatId" },
                        senderName = it.senderName,
                        forwardedAt = Instant.fromEpochMilliseconds(it.dateMs),
                    )
                },
                isMyself = message.isMyself,
                isSelfSent = message.isSelfSent,
                isAssociatedChannelPost = message.isAssociatedChannelPost,
                senderObservation = observedSender?.second,
            )
        }
        return ChatEvent(
            chatId = "telegram:${message.chatId}",
            receivedAt = receivedAt,
            occurredAt = Instant.fromEpochMilliseconds(if (edited) message.editDateMs ?: message.dateMs else message.dateMs),
            payload = payload,
        )
    }

    private fun observeSender(raw: JsonObject): Pair<ChatUser, SenderObservation> {
        fun optionalText(key: String): String? =
            (raw[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        val tag = optionalText("tag")
        val role = optionalText("role")
        val user = ChatUser(
            id = raw.getValue("id").jsonPrimitive.content,
            displayName = raw.getValue("displayName").jsonPrimitive.content,
            isBot = raw.getValue("isBot").jsonPrimitive.boolean,
            username = optionalText("username"),
            tag = tag,
            role = role,
        )
        val observation = SenderObservation(
            tag = if ("tag" in raw) Observed.Known(tag) else Observed.Unknown,
            role = if ("role" in raw) Observed.Known(role) else Observed.Unknown,
        )
        return user to observation
    }

    fun content(text: String, entities: List<TelegramEntity>): List<ChatContent> {
        val sorted = entities.filter {
            it.offset >= 0 && it.length > 0 && it.offset.toLong() + it.length <= text.length
        }.sortedWith(compareBy<TelegramEntity> { it.offset }.thenByDescending { it.length })

        fun render(start: Int, end: Int, nested: List<TelegramEntity>): List<ChatContent> {
            val result = mutableListOf<ChatContent>()
            var cursor = start
            var index = 0
            while (index < nested.size) {
                val entity = nested[index++]
                val entityEnd = entity.offset + entity.length
                if (entity.offset < cursor || entityEnd > end) continue
                if (entity.offset > cursor) result += ChatContent.Text(text.substring(cursor, entity.offset))
                val children = mutableListOf<TelegramEntity>()
                while (index < nested.size && nested[index].offset < entityEnd) {
                    val child = nested[index++]
                    if (child.offset + child.length <= entityEnd) children += child
                }
                val inner = render(entity.offset, entityEnd, children)
                val literal = text.substring(entity.offset, entityEnd)
                val node = when (entity.type) {
                    "attachment" -> entity.attachmentIndex?.let { ChatContent.AttachmentRef(it) }
                    "bold" -> ChatContent.Bold(inner)
                    "italic" -> ChatContent.Italic(inner)
                    "underline" -> ChatContent.Underline(inner)
                    "strikethrough" -> ChatContent.Strikethrough(inner)
                    "spoiler" -> ChatContent.Spoiler(inner)
                    "blockquote", "expandable_blockquote" -> ChatContent.Blockquote(inner)
                    "code" -> ChatContent.Code(literal)
                    "pre" -> ChatContent.Pre(literal, entity.language)
                    "url" -> ChatContent.Link(literal, inner)
                    "text_link" -> entity.url?.let { ChatContent.Link(it, inner) }
                    "mention", "text_mention" -> ChatContent.Mention(inner, entity.userId)
                    "bot_command" -> parseCommand(literal)
                    "custom_emoji" -> entity.customEmojiId?.let { ChatContent.CustomEmoji(it, inner) }
                    else -> null
                }
                if (node != null) result += node else result += inner
                cursor = entityEnd
            }
            if (cursor < end) result += ChatContent.Text(text.substring(cursor, end))
            return result
        }
        return render(0, text.length, sorted)
    }
}
