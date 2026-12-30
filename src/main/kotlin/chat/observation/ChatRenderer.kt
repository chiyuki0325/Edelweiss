package ink.chyk.edelweiss.chat.observation

import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatForwardInfo
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.literal
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant

/** 把一个聊天条目渲染为模型输入，时间戳取事件发生时间。 */
class ChatRenderer(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val nicknameOverride: Map<String, String> = emptyMap(),
) {
    fun renderMeta(chatId: String, chatName: String?): ResponseItem.Message {
        val attrs = buildList {
            add("chat-id=\"${escapeXmlAttr(chatId)}\"")
            chatName?.takeIf { it.isNotBlank() }?.let {
                add("chat-name=\"${escapeXmlAttr(it)}\"")
            }
        }
        return ResponseItem.Message("user", listOf(ContentItem.InputText("<meta ${attrs.joinToString(" ")}/>")))
    }

    fun renderUserProfile(user: ChatUser, occurredAt: Instant? = null): ResponseItem.Message {
        val attrs = buildList {
            add("uid=\"${escapeXmlAttr(user.id)}\"")
            for ((key, value) in user.profileFields(resolvedName(user)).attributes()) {
                value?.let { add("$key=\"${escapeXmlAttr(it)}\"") }
            }
            occurredAt?.let { add("t=\"${formatTimestamp(it)}\"") }
        }
        return ResponseItem.Message("user", listOf(ContentItem.InputText("<user-profile ${attrs.joinToString(" ")}/>")))
    }

    fun render(node: ChatNode, ids: MessageIdMapper): ResponseItem.Message? {
        val targetRowId = node.targetRowId
        fun targetId(id: String) = ids.modelVisibleId(id, targetRowId)
        fun text(value: String) = listOf(ContentItem.InputText(value))
        val content = when (node) {
            is ChatNode.Message -> {
                if (node.message.isSelfSent) return null
                renderMessage(
                    node,
                    ids.modelVisibleId(node.message.messageId, node.messageRowId),
                    node.message.replyToMessageId?.let(::targetId),
                )
            }
            is ChatNode.MessageEdited -> renderEdited(node, targetId(node.messageId))
            is ChatNode.MessageDeleted -> text(renderDeleted(node, targetId(node.messageId)))
            is ChatNode.BlockedMessage -> text(renderBlocked(node, ids.modelVisibleId(node.messageId, node.messageRowId)))
            is ChatNode.Reaction -> text(renderReaction(node, targetId(node.reaction.messageId)))
            is ChatNode.Service -> text(renderService(node, ids, targetRowId))
            is ChatNode.UserProfile -> return renderUserProfile(node.user, node.occurredAt)
            is ChatNode.UserUpdated -> listOfNotNull(renderUserUpdated(node)?.let(ContentItem::InputText))
        }
        if (content.isEmpty()) return null
        return ResponseItem.Message("user", content)
    }

    //region 消息

    private fun renderMessage(node: ChatNode.Message, id: String, replyId: String?): List<ContentItem> {
        val message = node.message
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(id)}\"")
            message.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            if (message.isMyself) add("myself=\"true\"")
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
            message.forwardInfo?.let {
                add("forwarded_from=\"${escapeXmlAttr(formatForwardSource(it))}\"")
            }
        }

        if (node.deletedAt != null) {
            return listOf(ContentItem.InputText("<message ${attrs.joinToString(" ")} deleted=\"true\"/>"))
        }

        val parts = buildList {
            addReplyPreview(message, node.replyTarget, replyId)?.let { add(it) }
            addBody(node.contentEventId, message.content, message.attachments)
        }
        val text = "<message ${attrs.joinToString(" ")}>\n${parts.joinToString("\n")}\n</message>"
        return listOf(ContentItem.InputText(text))
    }

    private fun renderBlocked(node: ChatNode.BlockedMessage, id: String): String =
        "<message id=\"${escapeXmlAttr(id)}\" " +
                "t=\"${formatTimestamp(node.occurredAt)}\" deleted=\"true\"/>"

    private fun renderDeleted(node: ChatNode.MessageDeleted, id: String): String =
        "<message-deleted id=\"${escapeXmlAttr(id)}\" " +
                "t=\"${formatTimestamp(node.occurredAt)}\"/>"

    /**
     * 已读后的编辑是一个独立节点，原消息仍然保留。
     * 编辑后的正文用 message-edited 包起来，模型可以把它当作一条后续更新。
     */
    private fun renderEdited(node: ChatNode.MessageEdited, id: String): List<ContentItem> {
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(id)}\"")
            node.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
        }
        val parts = buildList {
            addBody(node.contentEventId, node.content, node.attachments)
        }
        val text = if (parts.isEmpty()) {
            "<message-edited ${attrs.joinToString(" ")}/>"
        } else {
            "<message-edited ${attrs.joinToString(" ")}>\n${parts.joinToString("\n")}\n</message-edited>"
        }
        return listOf(ContentItem.InputText(text))
    }

    private fun addReplyPreview(
        message: ChatEventPayload.Message,
        target: MessageSnapshot?,
        replyToMessageId: String?,
    ): String? {
        if (replyToMessageId == null) return null
        if (target == null) return "<in-reply-to id=\"${escapeXmlAttr(replyToMessageId)}\"/>"
        val quote = message.replyQuoteText?.takeIf { it.isNotEmpty() }
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(replyToMessageId)}\"")
            target.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            if (quote != null) add("quoted=\"true\"")
        }
        val preview = if (quote != null) {
            escapeXmlText(truncateRenderedContent(quote, REPLY_PREVIEW_MAX_CHARS))
        } else {
            val content = target.content.filterNot { it is ChatContent.LinkPreview }
            truncateRenderedContent(renderContent(content), REPLY_PREVIEW_MAX_CHARS)
        }
        return "<in-reply-to ${attrs.joinToString(" ")}>$preview</in-reply-to>"
    }

    private fun MutableList<String>.addBody(
        eventId: Long?,
        content: List<ChatContent>,
        attachments: List<ChatAttachment?>,
    ) {
        val referenced = mutableSetOf<Int>()
        val body = content.joinToString("") { node ->
            when (node) {
                is ChatContent.LinkPreview -> ""
                is ChatContent.AttachmentRef -> {
                    referenced.add(node.index)
                    attachments.getOrNull(node.index)?.let { renderAttachment(it, eventId, node.index) }
                        ?: "[Attachment unavailable]"
                }
                else -> renderContentNode(node)
            }
        }
        if (body.isNotEmpty()) add(body)
        for (node in content) {
            if (node is ChatContent.LinkPreview) {
                val preview = renderLinkPreview(node)
                if (preview.isNotEmpty()) add(preview)
            }
        }
        for ((index, attachment) in attachments.withIndex()) {
            if (attachment != null && index !in referenced) add(renderAttachment(attachment, eventId, index))
        }
    }

    //endregion

    //region 事件

    private fun renderReaction(node: ChatNode.Reaction, id: String): String {
        val reaction = node.reaction
        val attrs = buildList {
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
            add("message_id=\"${escapeXmlAttr(id)}\"")
            add("emoji=\"${escapeXmlAttr(reaction.emoji)}\"")
            if (reaction.count > 1) add("count=\"${reaction.count}\"")
            reaction.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
        }
        return "<reaction-added ${attrs.joinToString(" ")}/>"
    }

    private fun renderService(node: ChatNode.Service, ids: MessageIdMapper, targetRowId: Long?): String {
        val action = node.service.action
        val t = formatTimestamp(node.occurredAt)
        val actor = node.service.actor
            ?.let { " actor=\"${escapeXmlAttr(formatSender(it))}\"" }
            .orEmpty()

        return when (action) {
            is ChatServiceAction.MembersJoined ->
                "<members-joined t=\"$t\"$actor " +
                        "members=\"${escapeXmlAttr(action.members.joinToString(", ") { formatSender(it) })}\"/>"

            is ChatServiceAction.MemberLeft ->
                "<member-left t=\"$t\"$actor " +
                        "member=\"${escapeXmlAttr(formatSender(action.member))}\"/>"

            is ChatServiceAction.MuteChanged -> {
                val target = action.member?.let { " member=\"${escapeXmlAttr(formatSender(it))}\"" }.orEmpty()
                val duration = action.durationSeconds?.let { " duration_seconds=\"$it\"" }.orEmpty()
                val scope = if (action.member == null) "chat" else "member"
                val change = if (action.muted) "muted" else "unmuted"
                "<$scope-$change t=\"$t\"$actor$target$duration/>"
            }

            is ChatServiceAction.MemberRoleChanged ->
                "<member-role-changed t=\"$t\"$actor member=\"${escapeXmlAttr(formatSender(action.member))}\" " +
                        "role=\"${escapeXmlAttr(action.role)}\"/>"

            is ChatServiceAction.ChatRenamed ->
                "<chat-renamed t=\"$t\"$actor to=\"${escapeXmlAttr(action.newTitle)}\"/>"

            ChatServiceAction.ChatPhotoChanged ->
                "<chat-photo-changed t=\"$t\"$actor/>"

            ChatServiceAction.ChatPhotoDeleted ->
                "<chat-photo-deleted t=\"$t\"$actor/>"

            is ChatServiceAction.MessagePinned -> {
                val head = "<message-pinned t=\"$t\"$actor " +
                        "message_id=\"${escapeXmlAttr(ids.modelVisibleId(action.messageId, targetRowId))}\""
                val preview = node.pinnedMessage?.let { message ->
                    val rendered = renderContent(message.content.filterNot { it is ChatContent.LinkPreview })
                    if (rendered.isEmpty()) null else ">$rendered</message-pinned>"
                }
                preview?.let { "$head$it" } ?: "$head/>"
            }
        }
    }

    private fun renderUserUpdated(node: ChatNode.UserUpdated): String? {
        val prev = node.previousUser.profileFields(resolvedName(node.previousUser)).attributes()
        val curr = node.currentUser.profileFields(resolvedName(node.currentUser)).attributes()
        val diffs = buildList {
            for ((before, after) in prev.zip(curr)) {
                if (before.second == after.second) continue
                val key = before.first
                before.second?.let { add("from-$key=\"${escapeXmlAttr(it)}\"") }
                after.second?.let { add("to-$key=\"${escapeXmlAttr(it)}\"") }
            }
        }
        if (diffs.isEmpty()) return null
        return "<user-updated uid=\"${escapeXmlAttr(node.currentUser.id)}\" " +
                "t=\"${formatTimestamp(node.occurredAt)}\" ${diffs.joinToString(" ")}/>"
    }

    //endregion

    //region 正文

    private fun renderContent(nodes: List<ChatContent>): String =
        nodes.joinToString("") { renderContentNode(it) }

    /**
     * 用 Markdown 标记包住渲染后的正文。
     *
     * 客户端编辑消息后可能留下长度为零或没有子节点的格式实体，正文为空时不再套标记，
     * 否则模型会在正文里读到一个孤立的 `****`。
     */
    private fun wrapMarkdown(marker: String, inner: String): String =
        if (inner.isEmpty()) "" else "$marker$inner$marker"

    private fun renderContentNode(node: ChatContent): String = when (node) {
        is ChatContent.AttachmentRef -> "[Attachment]"
        is ChatContent.Text -> escapeXmlText(node.text)
        is ChatContent.Code -> inlineCode(node.text)
        is ChatContent.Pre -> fencedCode(node.text, node.language)
        is ChatContent.Command -> escapeXmlText(node.literal)
        is ChatContent.Bold -> wrapMarkdown("**", renderContent(node.children))
        is ChatContent.Italic -> wrapMarkdown("*", renderContent(node.children))
        is ChatContent.Underline -> wrapMarkdown("__", renderContent(node.children))
        is ChatContent.Strikethrough -> wrapMarkdown("~~", renderContent(node.children))
        is ChatContent.Spoiler -> wrapMarkdown("||", renderContent(node.children))
        is ChatContent.Blockquote -> renderContent(node.children).takeIf { it.isNotEmpty() }
            ?.split("\n")
            ?.joinToString("\n") { "> $it" }
            .orEmpty()

        is ChatContent.Link -> "[${renderContent(node.children)}]" +
                "(${escapeXmlAttr(node.url.replace(Regex("([\\\\()])"), "\\\\$1"))})"

        is ChatContent.LinkPreview -> renderLinkPreview(node)
        is ChatContent.Mention -> renderContent(node.children)
        is ChatContent.Face -> escapeXmlText(node.text)
        is ChatContent.CustomEmoji -> renderCustomEmoji(node)

        is ChatContent.Forward -> "<forwarded-messages>" + node.messages.joinToString("") { message ->
            val senderName = message.senderId?.let { nicknameOverride[it] } ?: message.senderName
            val sender = message.senderId?.let { "$senderName ($it)" } ?: senderName
            "<forwarded-message sender=\"${escapeXmlAttr(sender)}\">" +
                    "${renderContent(message.content)}</forwarded-message>"
        } + "</forwarded-messages>"

        is ChatContent.Rich -> escapeXmlText(node.text)
    }

    /**
     * custom emoji 用标签包住描述，和正文区分开；没有描述时退回 emoji 字符本身。
     */
    private fun renderCustomEmoji(node: ChatContent.CustomEmoji): String {
        val altText = node.altText?.takeIf { it.isNotEmpty() }
        val error = node.altTextError?.takeIf { it.isNotEmpty() }
        return when {
            altText != null -> {
                val pack = node.stickerSetName?.takeIf { it.isNotEmpty() }
                    ?.let { " pack=\"${escapeXmlAttr(it)}\"" }
                    .orEmpty()
                "<custom-emoji$pack>${escapeXmlText(altText)}</custom-emoji>"
            }
            error != null -> "<custom-emoji error=\"${escapeXmlAttr(error)}\"/>"
            else -> renderContent(node.children)
        }
    }

    /**
     * 正文已经带有链接本身，link preview 只补充模型看不到的标题和摘要。
     * 没有可渲染的元数据时不生成空标签。
     */
    private fun renderLinkPreview(node: ChatContent.LinkPreview): String {
        val description = node.description?.takeIf { it.isNotEmpty() }
        val attrs = buildList {
            node.siteName?.takeIf { it.isNotEmpty() }?.let { add("site=\"${escapeXmlAttr(it)}\"") }
            node.title?.takeIf { it.isNotEmpty() }?.let { add("title=\"${escapeXmlAttr(it)}\"") }
        }
        if (attrs.isEmpty() && description == null) return ""
        val open = if (attrs.isEmpty()) "<link-preview" else "<link-preview ${attrs.joinToString(" ")}"
        return if (description == null) {
            "$open/>"
        } else {
            "$open>${escapeXmlText(description)}</link-preview>"
        }
    }

    //endregion

    //region 附件

    private fun renderAttachment(attachment: ChatAttachment, eventId: Long?, index: Int): String {
        val attrs = buildList {
            add("type=\"${attachment.type.xmlName}\"")
            attachment.mimeType?.let { add("mime=\"${escapeXmlAttr(it)}\"") }
            attachment.fileName?.let { add("name=\"${escapeXmlAttr(it)}\"") }
            val width = attachment.width
            val height = attachment.height
            if (width != null && height != null) add("size=\"${width}x$height\"")
            attachment.duration?.let { add("duration=\"${it.inWholeSeconds}\"") }
            attachment.stickerSetName?.let { add("pack=\"${escapeXmlAttr(it)}\"") }
            // 两样都没有说明入站时既没归档成功、平台引用也没留下，这个附件没有可下载的句柄。
            if (eventId != null && (attachment.mediaId != null || attachment.fileRef != null)) {
                add("file-id=\"${escapeXmlAttr("$eventId:$index")}\"")
            }
            if (attachment.hasSpoiler) add("spoiler=\"true\"")
        }

        val altText = attachment.altText?.takeIf { it.isNotEmpty() }
        if (altText != null) {
            val tag = when {
                attachment.type == ChatAttachmentType.STICKER -> "sticker"
                attachment.type == ChatAttachmentType.ANIMATION -> "animation"
                else -> "image"
            }
            return "<$tag ${attrs.joinToString(" ")}>${escapeXmlText(altText)}</$tag>"
        }
        return "<attachment ${attrs.joinToString(" ")}/>"
    }

    //endregion

    //region 格式化

    private fun resolvedName(user: ChatUser): String =
        nicknameOverride[user.id] ?: user.displayName.ifEmpty { user.username ?: user.id }

    private fun formatSender(user: ChatUser): String {
        val displayName = resolvedName(user)
        if (user.username != null && user.username != displayName) {
            return "$displayName (@${user.username})"
        }
        // 短数字 ID 一般是 QQ 号，补在名字后面帮助模型区分同名用户。
        if (user.id.length < 12 && displayName != user.id) return "$displayName (${user.id})"
        return displayName
    }

    private fun formatForwardSource(info: ChatForwardInfo): String =
        info.sender?.let(::formatSender)
            ?: info.senderName
            ?: info.fromUserId?.let { "user:$it" }
            ?: info.fromChatId?.let { "chat:$it" }
            ?: "unknown"

    private fun formatTimestamp(at: Instant): String {
        val javaInstant = java.time.Instant.ofEpochSecond(at.epochSeconds, at.nanosecondsOfSecond.toLong())
        return TIMESTAMP_FORMAT.format(javaInstant.atZone(zone))
    }

    //endregion

    private companion object {
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        const val REPLY_PREVIEW_MAX_CHARS = 100
    }
}

private val ChatAttachmentType.xmlName: String
    get() = when (this) {
        ChatAttachmentType.PHOTO -> "photo"
        ChatAttachmentType.STICKER -> "sticker"
        ChatAttachmentType.ANIMATION -> "animation"
        ChatAttachmentType.VIDEO -> "video"
        ChatAttachmentType.VIDEO_NOTE -> "video_note"
        ChatAttachmentType.AUDIO -> "audio"
        ChatAttachmentType.VOICE -> "voice"
        ChatAttachmentType.DOCUMENT -> "document"
    }

private fun inlineCode(text: String): String {
    val longestRun = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    val delimiter = "`".repeat(longestRun + 1)
    val padding = if (text.startsWith('`') || text.endsWith('`')) " " else ""
    return "$delimiter$padding${escapeXmlText(text)}$padding$delimiter"
}

private fun fencedCode(text: String, language: String?): String {
    val longestRun = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(2, longestRun) + 1)
    val safeLanguage = language?.replace(Regex("[^\\w+.-]"), "").orEmpty()
    return "$fence$safeLanguage\n${escapeXmlText(text)}\n$fence"
}

private fun truncateRenderedContent(content: String, maxLength: Int): String {
    if (content.length <= maxLength) return content
    var cutAt = maxLength
    // 不要从代理对中间截断，否则会留下半个 emoji。
    if (content[cutAt - 1].isHighSurrogate()) cutAt--
    return "${content.substring(0, cutAt)}…"
}
