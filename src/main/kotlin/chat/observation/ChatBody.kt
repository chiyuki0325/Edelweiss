package ink.chyk.edelweiss.chat.observation

import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.literal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 纯文本直接放在 text，混排正文用 content 保存文本和媒体的相对位置。 */
internal fun JsonObjectBuilder.putBody(parts: List<JsonElement>) {
    if (parts.isEmpty()) return
    val text = parts.singleOrNull() as? JsonPrimitive
    if (text != null) put("text", text) else put("content", JsonArray(parts))
}

internal fun projectBody(
    content: List<ChatContent>,
    attachments: List<ChatAttachment?>,
    eventId: Long?,
    nicknames: Map<String, String>,
): List<JsonElement> {
    val body = Body(nicknames)
    val referenced = mutableSetOf<Int>()
    for (node in content) {
        when (node) {
            is ChatContent.LinkPreview -> continue
            is ChatContent.AttachmentRef -> {
                referenced.add(node.index)
                val file = attachments.getOrNull(node.index)
                if (file == null) body.text("[Attachment unavailable]")
                else body.element(attachment(file, eventId, node.index))
            }
            else -> body.append(node)
        }
    }
    content.filterIsInstance<ChatContent.LinkPreview>().forEach(body::append)
    attachments.forEachIndexed { index, file ->
        if (file != null && index !in referenced) body.element(attachment(file, eventId, index))
    }
    return body.finish()
}

internal fun previewText(nodes: List<ChatContent>, nicknames: Map<String, String>): String {
    fun flatten(part: JsonElement): String {
        if (part is JsonPrimitive) return part.content
        val obj = part.jsonObject
        val sender = obj["sender"]?.let { it.jsonPrimitive.content + ": " }.orEmpty()
        return sender + (obj["text"]?.jsonPrimitive?.content
            ?: obj["content"]?.jsonArray?.joinToString("", transform = ::flatten) ?: "[Attachment]")
    }
    return Body(nicknames).apply {
        nodes.filterNot { it is ChatContent.LinkPreview }.forEach(::append)
    }.finish().joinToString("", transform = ::flatten)
}

//region 正文

private class Body(private val nicknames: Map<String, String>) {
    private val parts = mutableListOf<JsonElement>()
    private val buffer = StringBuilder()

    fun text(value: String) {
        buffer.append(value)
    }

    private fun flush() {
        if (buffer.isNotEmpty()) {
            parts.add(JsonPrimitive(buffer.toString()))
            buffer.clear()
        }
    }

    fun element(value: JsonObject) {
        flush()
        parts.add(value)
    }

    fun finish(): List<JsonElement> {
        flush()
        return parts
    }

    private fun nested(nodes: List<ChatContent>) = Body(nicknames).apply { nodes.forEach(::append) }.finish()

    private fun formatted(nodes: List<ChatContent>, start: String, end: String = start, quote: Boolean = false) {
        val children = nested(nodes)
        if (children.isEmpty()) return
        text(start)
        for (part in children) {
            if (part is JsonPrimitive) text(if (quote) part.content.replace("\n", "\n> ") else part.content)
            else element(part.jsonObject)
        }
        text(end)
    }

    fun append(node: ChatContent) {
        when (node) {
            is ChatContent.AttachmentRef -> text("[Attachment]")
            is ChatContent.Text -> text(node.text)
            is ChatContent.Code -> text(inlineCode(node.text))
            is ChatContent.Pre -> text(fencedCode(node.text, node.language))
            is ChatContent.Command -> text(node.literal)
            is ChatContent.Bold -> formatted(node.children, "**")
            is ChatContent.Italic -> formatted(node.children, "*")
            is ChatContent.Underline -> formatted(node.children, "__")
            is ChatContent.Strikethrough -> formatted(node.children, "~~")
            is ChatContent.Spoiler -> formatted(node.children, "||")
            is ChatContent.Blockquote -> formatted(node.children, "> ", "", quote = true)
            is ChatContent.Link -> {
                val url = node.url.replace(Regex("([\\\\()])"), "\\\\$1")
                formatted(node.children, "[", "]($url)")
            }
            is ChatContent.Mention -> node.children.forEach(::append)
            is ChatContent.Face -> text(node.text)
            is ChatContent.Rich -> text(node.text)
            is ChatContent.LinkPreview -> {
                if (listOf(node.siteName, node.title, node.description).all { it.isNullOrEmpty() }) return
                element(buildJsonObject {
                    put("type", "link_preview")
                    node.siteName?.takeIf(String::isNotEmpty)?.let { put("site", it) }
                    node.title?.takeIf(String::isNotEmpty)?.let { put("title", it) }
                    node.description?.takeIf(String::isNotEmpty)?.let { put("text", it) }
                })
            }
            is ChatContent.CustomEmoji -> {
                val alt = node.altText
                val error = node.altTextError
                if (alt.isNullOrEmpty() && error.isNullOrEmpty()) {
                    node.children.forEach(::append)
                    return
                }
                element(buildJsonObject {
                    put("type", "custom_emoji")
                    if (!alt.isNullOrEmpty()) {
                        node.stickerSetName?.takeIf(String::isNotEmpty)?.let { put("pack", it) }
                        put("text", alt)
                    } else put("error", error)
                })
            }
            is ChatContent.Forward -> element(buildJsonObject {
                put("type", "forwarded_messages")
                putBody(node.messages.map { message ->
                    buildJsonObject {
                        put("type", "forwarded_message")
                        put("sender", message.senderId?.let { nicknames[it] } ?: message.senderName)
                        putBody(nested(message.content))
                    }
                })
            })
        }
    }
}

private fun inlineCode(text: String): String {
    val longestRun = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    val delimiter = "`".repeat(longestRun + 1)
    val padding = if (text.startsWith('`') || text.endsWith('`')) " " else ""
    return "$delimiter$padding$text$padding$delimiter"
}

private fun fencedCode(text: String, language: String?): String {
    val longestRun = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(2, longestRun) + 1)
    val safeLanguage = language?.replace(Regex("[^\\w+.-]"), "").orEmpty()
    return "$fence$safeLanguage\n$text\n$fence"
}

//endregion

private fun attachment(file: ChatAttachment, eventId: Long?, index: Int) = buildJsonObject {
    val alt = file.altText?.takeIf(String::isNotEmpty)
    val tag = when {
        alt == null -> "attachment"
        file.type == ChatAttachmentType.STICKER -> "sticker"
        file.type == ChatAttachmentType.ANIMATION -> "animation"
        else -> "image"
    }
    put("type", tag)
    put("media_type", file.type.name.lowercase())
    file.mimeType?.let { put("mime", it) }
    file.fileName?.let { put("name", it) }
    if (file.width != null && file.height != null) put("size", "${file.width}x${file.height}")
    file.duration?.let { put("duration", it.inWholeSeconds) }
    file.stickerSetName?.let { put("pack", it) }
    if (eventId != null && (file.mediaId != null || file.fileRef != null)) put("file_id", "$eventId:$index")
    if (file.hasSpoiler) put("spoiler", true)
    alt?.let { put("text", it) }
}
