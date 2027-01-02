package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.WorkMetadataRenderer
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** 子代理信箱里的消息类型。写入数据库时使用小写名称。 */
enum class AgentMessageType {
    TASK,
    MESSAGE,
    RESULT,
    ERROR,
    ;

    val wireName: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String): AgentMessageType =
            entries.firstOrNull { it.wireName == value.lowercase() }
                ?: error("Unknown agent message type: $value")
    }
}

/**
 * 一条写进某个 agent 收件箱的消息。
 */
@Serializable
data class AgentMessage(
    val id: Long,
    val from: String,
    val to: String,
    val type: AgentMessageType,
    val content: String,
    val at: Instant,
    val parentId: String? = null,
    val metadata: JsonObject = EMPTY_METADATA,
) {
    val fromAgent: String get() = from
    val toAgent: String get() = to

    /** 发送方是否就是收信人的父代理。 */
    fun isFromParent(parent: String?): Boolean = parent != null && from == parent

    /** 渲染成模型上下文里的一条 `<agent-message>` user 消息。 */
    fun render(renderMetadata: WorkMetadataRenderer, zone: ZoneId = ZoneId.systemDefault()): String {
        val displayedFrom = if (isFromParent(parentId)) "parent" else localChildId(to, from)
        return buildString {
            append("<agent-message from=\"")
            append(escapeXmlAttr(displayedFrom))
            append("\" type=\"")
            append(type.wireName)
            append("\" at=\"")
            append(formatTimestamp(at, zone))
            append("\">")
            append(renderMetadata(metadata))
            append(escapeXmlText(content))
            append("</agent-message>")
        }
    }
}

private val AGENT_MESSAGE_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

private fun formatTimestamp(instant: Instant, zone: ZoneId): String {
    val javaInstant = java.time.Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong())
    return AGENT_MESSAGE_TIME_FORMAT.format(javaInstant.atZone(zone))
}
