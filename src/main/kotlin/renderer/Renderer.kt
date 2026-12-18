package ink.chyk.edelweiss.renderer

import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatAttachmentType
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatForwardInfo
import ink.chyk.edelweiss.adapter.models.ChatServiceAction
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.literal
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.MessageSnapshot
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant

/**
 * 把 [IntermediateContext] 渲染成外部世界时间线。
 *
 * 渲染只读投影器快照，不保存状态；相同输入和相同配置总是得到相同输出。
 * 节点顺序沿用投影器，[RenderedContextNode.seq] 取事件序号；XML 里的 `t` 仍显示事件发生时间。
 *
 * 当前系统自己发送的 [ChatEventPayload.Message.isSelfSent] 消息会被丢弃。这类消息已经作为
 * send_message 工具结果进入 step journal，再按外部消息出现会让模型看到重复内容。
 * 同一 messageId 的重复投递由投影器合并，这里不重复处理。
 *
 * 平台事件没有携带时区偏移，时间戳只能按渲染配置的时区显示。
 *
 * 主聊天模型只处理文本：附件只渲染 `altText` 和元数据，不再把缩略图直接塞进模型输入。
 */
class Renderer(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val nicknameOverride: Map<String, String> = emptyMap(),
) {
    fun render(context: IntermediateContext): RenderedContext {
        val rendered = ArrayList<RenderedContextNode>(context.nodes.size)
        for (node in context.nodes) {
            rendered += renderNode(node) ?: continue
        }
        return RenderedContext(context.chatTitle, rendered)
    }

    /**
     * 渲染单个上下文节点；机器人自己发送的回声（[ChatEventPayload.Message.isSelfSent]）返回 null。
     *
     * 压缩候选估算会按事件对应的节点区间单独调用它，因此这里必须与 [render] 共用同一套分支，
     * 否则 XML 外壳、纯图片 `altText` 与回声过滤会算得和真实上下文不一致。
     */
    fun renderNode(node: ContextNode): RenderedContextNode? {
        val content: List<LlmInputContent>? = when (node) {
            is ContextNode.Message ->
                if (node.message.isSelfSent) null else renderMessage(node)

            is ContextNode.MessageEdited -> renderEdited(node)
            is ContextNode.MessageDeleted -> listOf(LlmInputContent.Text(renderDeleted(node)))
            is ContextNode.BlockedMessage -> listOf(LlmInputContent.Text(renderBlocked(node)))
            is ContextNode.Reaction -> listOf(LlmInputContent.Text(renderReaction(node)))
            is ContextNode.Service -> listOf(LlmInputContent.Text(renderService(node)))
            is ContextNode.UserRenamed -> listOf(LlmInputContent.Text(renderUserRenamed(node)))
        }
        if (content.isNullOrEmpty()) return null
        return RenderedContextNode(node.seq, content)
    }

    //region 消息

    private fun renderMessage(node: ContextNode.Message): List<LlmInputContent> {
        val message = node.message
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(message.messageId)}\"")
            message.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            if (message.isMyself) add("myself=\"true\"")
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
            node.editedAt?.let { add("edited=\"${formatTimestamp(it)}\"") }
            message.forwardInfo?.let {
                add("forwarded_from=\"${escapeXmlAttr(formatForwardSource(it))}\"")
            }
        }

        if (node.deletedAt != null) {
            return listOf(LlmInputContent.Text("<message ${attrs.joinToString(" ")} deleted=\"true\"/>"))
        }

        val parts = buildList {
            addReplyPreview(message, node.replyTarget)?.let { add(it) }
            addBody(message.content)
            addAttachments(message.messageId, message.attachments)
        }
        val text = "<message ${attrs.joinToString(" ")}>\n${parts.joinToString("\n")}\n</message>"
        return listOf(LlmInputContent.Text(text))
    }

    private fun renderBlocked(node: ContextNode.BlockedMessage): String =
        "<message id=\"${escapeXmlAttr(node.messageId)}\" " +
                "t=\"${formatTimestamp(node.occurredAt)}\" deleted=\"true\"/>"

    private fun renderDeleted(node: ContextNode.MessageDeleted): String =
        "<message-deleted id=\"${escapeXmlAttr(node.messageId)}\" " +
                "t=\"${formatTimestamp(node.occurredAt)}\"/>"

    /**
     * append only 模式下的编辑是一个独立节点，原消息仍然保留。
     * 编辑后的正文用 message-edited 包起来，模型可以把它当作一条后续更新。
     */
    private fun renderEdited(node: ContextNode.MessageEdited): List<LlmInputContent> {
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(node.messageId)}\"")
            node.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
        }
        val parts = buildList {
            addBody(node.content)
            addAttachments(node.messageId, node.attachments)
        }
        val text = if (parts.isEmpty()) {
            "<message-edited ${attrs.joinToString(" ")}/>"
        } else {
            "<message-edited ${attrs.joinToString(" ")}>\n${parts.joinToString("\n")}\n</message-edited>"
        }
        return listOf(LlmInputContent.Text(text))
    }

    private fun addReplyPreview(message: ChatEventPayload.Message, target: MessageSnapshot?): String? {
        val replyToMessageId = message.replyToMessageId ?: return null
        val attrs = buildList {
            add("id=\"${escapeXmlAttr(replyToMessageId)}\"")
            target?.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
            message.replyQuoteText?.let { add("quote=\"${escapeXmlAttr(it)}\"") }
        }
        val content = target?.content?.filterNot { it is ChatContent.LinkPreview }
        val preview = if (content.isNullOrEmpty()) {
            ""
        } else {
            truncateRenderedContent(renderContent(content), REPLY_PREVIEW_MAX_CHARS)
        }
        return "<in-reply-to ${attrs.joinToString(" ")}>$preview</in-reply-to>"
    }

    private fun MutableList<String>.addBody(content: List<ChatContent>) {
        val body = renderContent(content.filterNot { it is ChatContent.LinkPreview })
        if (body.isNotEmpty()) add(body)
        for (node in content) {
            if (node is ChatContent.LinkPreview) {
                val preview = renderLinkPreview(node)
                if (preview.isNotEmpty()) add(preview)
            }
        }
    }

    private fun MutableList<String>.addAttachments(messageId: String, attachments: List<ChatAttachment>) {
        for ((index, attachment) in attachments.withIndex()) {
            add(renderAttachment(attachment, messageId, index))
        }
    }

    //endregion

    //region 事件

    private fun renderReaction(node: ContextNode.Reaction): String {
        val reaction = node.reaction
        val attrs = buildList {
            add("type=\"reaction_added\"")
            add("t=\"${formatTimestamp(node.occurredAt)}\"")
            add("message_id=\"${escapeXmlAttr(reaction.messageId)}\"")
            add("emoji=\"${escapeXmlAttr(reaction.emoji)}\"")
            if (reaction.count > 1) add("count=\"${reaction.count}\"")
            reaction.sender?.let { add("sender=\"${escapeXmlAttr(formatSender(it))}\"") }
        }
        return "<event ${attrs.joinToString(" ")}/>"
    }

    private fun renderService(node: ContextNode.Service): String {
        val action = node.service.action
        val t = formatTimestamp(node.occurredAt)
        val actor = node.service.actor
            ?.let { " actor=\"${escapeXmlAttr(formatSender(it))}\"" }
            .orEmpty()

        return when (action) {
            is ChatServiceAction.MembersJoined ->
                "<event type=\"members_joined\" t=\"$t\"$actor " +
                        "members=\"${escapeXmlAttr(action.members.joinToString(", ") { formatSender(it) })}\"/>"

            is ChatServiceAction.MemberLeft ->
                "<event type=\"member_left\" t=\"$t\"$actor " +
                        "member=\"${escapeXmlAttr(formatSender(action.member))}\"/>"

            is ChatServiceAction.ChatRenamed ->
                "<event type=\"chat_renamed\" t=\"$t\"$actor to=\"${escapeXmlAttr(action.newTitle)}\"/>"

            ChatServiceAction.ChatPhotoChanged ->
                "<event type=\"chat_photo_changed\" t=\"$t\"$actor/>"

            ChatServiceAction.ChatPhotoDeleted ->
                "<event type=\"chat_photo_deleted\" t=\"$t\"$actor/>"

            is ChatServiceAction.MessagePinned -> {
                val head = "<event type=\"message_pinned\" t=\"$t\"$actor " +
                        "message_id=\"${escapeXmlAttr(action.messageId)}\""
                val preview = node.pinnedMessage?.let { message ->
                    val rendered = renderContent(message.content.filterNot { it is ChatContent.LinkPreview })
                    if (rendered.isEmpty()) null else ">$rendered</event>"
                }
                preview?.let { "$head$it" } ?: "$head/>"
            }
        }
    }

    private fun renderUserRenamed(node: ContextNode.UserRenamed): String =
        "<event type=\"name_change\" t=\"${formatTimestamp(node.occurredAt)}\" " +
                "from_name=\"${escapeXmlAttr(formatSender(node.previousUser))}\" " +
                "to_name=\"${escapeXmlAttr(formatSender(node.currentUser))}\"/>"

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

    private fun renderAttachment(attachment: ChatAttachment, messageId: String, index: Int): String {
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
            if (attachment.mediaId != null || attachment.fileRef != null) {
                add("file-id=\"${escapeXmlAttr("$messageId:$index")}\"")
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

    private fun formatSender(user: ChatUser): String {
        val displayName = nicknameOverride[user.id] ?: user.displayName.ifEmpty { user.username ?: user.id }
        if (user.username != null && user.username != displayName) {
            return "$displayName (@${user.username})"
        }
        // 短数字 ID 一般是 QQ 号，补在名字后面帮助模型区分同名用户。
        if (user.id.length < 12) return "$displayName (${user.id})"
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
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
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
