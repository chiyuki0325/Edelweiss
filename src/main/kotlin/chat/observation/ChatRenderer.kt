package ink.chyk.edelweiss.chat.observation

import ink.chyk.edelweiss.agent.session.ItemRenderer
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 只读取观察时保存的字段，重放时沿用当时的名字、时区和引用。 */
internal object ChatRenderer : ItemRenderer {
    override fun render(item: ApplicationItem): ResponseItem.Message {
        require(item.type == CHAT_ITEM) { "Unsupported item type: ${item.type}" }
        val payload = Json.parseToJsonElement(item.raw).jsonObject
        return inputMessage("user", buildString { element(payload) })
    }

    private val timestamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssXX")
    private val name = Regex("[a-z][a-z0-9_]*")

    private fun xmlName(key: String): String {
        require(name.matches(key)) { "Invalid chat field name: $key" }
        return key.replace('_', '-')
    }

    private fun StringBuilder.element(obj: JsonObject, tag: String = xmlName(obj.getValue("type").jsonPrimitive.content)) {
        append('<').append(tag)
        for ((key, value) in obj) {
            val attr = when (key) {
                "type", "text", "content", "reply_to" -> continue
                "media_type" -> "type"
                else -> xmlName(key)
            }
            val raw = value.jsonPrimitive.content
            val escaped = escapeXmlAttr(if (key == "time") timestamp.format(OffsetDateTime.parse(raw)) else raw)
                .replace("\n", "&#10;").replace("\r", "&#13;").replace("\t", "&#9;")
            append(' ').append(attr).append("=\"").append(escaped).append('"')
        }
        val reply = obj["reply_to"]
        val text = obj["text"]
        val content = obj["content"]
        if (reply == null && text == null && content == null) {
            append("/>")
            return
        }
        append('>')
        if (reply != null) {
            element(reply.jsonObject, "in-reply-to")
            append('\n')
        }
        if (text != null) appendText(text.jsonPrimitive.content)
        content?.jsonArray?.forEach { part ->
            if (part is JsonPrimitive) appendText(part.content) else element(part.jsonObject)
        }
        append("</").append(tag).append('>')
    }

    private fun StringBuilder.appendText(value: String) {
        append(escapeXmlText(value).replace("\r", "&#13;"))
    }
}
