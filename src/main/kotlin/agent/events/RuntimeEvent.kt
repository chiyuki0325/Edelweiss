package ink.chyk.edelweiss.agent.events

import ink.chyk.edelweiss.agent.TaskBasis
import ink.chyk.edelweiss.agent.background.appendTaskMotivation
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 系统写入 agent 上下文前缀的运行时事件载荷。
 *
 * 每种事件对应一种确定的 `<runtime-event type="...">` XML 渲染格式；未知类型退回 [Raw]，避免回放旧库或跨版本恢复时崩溃。
 */
sealed interface RuntimeEventPayload {
    val type: String

    /** 后台任务长时间无新输出时推送的状态检查事件。 */
    @Serializable
    data class TaskStillRunning(
        @SerialName("task_id") val taskId: Long,
        val tool: String,
        @SerialName("original_motivation") val originalMotivation: String? = null,
        val intention: String? = null,
        @SerialName("task_basis") val taskBasis: TaskBasis? = null,
        @SerialName("output_file") val outputFile: String? = null,
        @SerialName("elapsed_sec") val elapsedSec: Long,
        @SerialName("no_output_sec") val noOutputSec: Long? = null,
        @SerialName("recent_output") val recentOutput: String? = null,
    ) : RuntimeEventPayload {
        override val type: String get() = TYPE

        companion object {
            const val TYPE = "task_still_running"
        }
    }

    /** 兜底表示：当前代码不认识的事件类型按原文回放。 */
    data class Raw(
        override val type: String,
        val body: String,
    ) : RuntimeEventPayload
}

/**
 * 一条已进入时间线的系统运行时事件。
 *
 * 与聊天消息、后台任务终态记录共用全局 `seq`，在 [ink.chyk.edelweiss.agent.AgentContext] 中按序归并，
 * 并通过确定性 XML 渲染保证跨重启恢复后 KV 缓存前缀一致。
 */
data class RuntimeEvent(
    val id: Long,
    override val seq: Long,
    val agentId: String,
    val payload: RuntimeEventPayload,
    val at: Instant,
) : TimelineEntry {
    val type: String get() = payload.type
    val taskBasis get() = (payload as? RuntimeEventPayload.TaskStillRunning)?.taskBasis

    override fun toMessages(): List<LlmMessage> = listOf(
        LlmMessage.User(listOf(LlmInputContent.Text(renderXml()))),
    )

    internal fun renderXml(zone: ZoneId = ZoneId.systemDefault()): String {
        val timestamp = formatTimestamp(at, zone)
        return when (val current = payload) {
            is RuntimeEventPayload.TaskStillRunning -> buildString {
                append(
                    "<runtime-event type=\"${escapeXmlAttr(current.type)}\" " +
                        "task-id=\"${current.taskId}\" " +
                        "tool=\"${escapeXmlAttr(current.tool)}\" " +
                        "elapsed=\"${formatDurationCompact(current.elapsedSec)}\"",
                )
                current.noOutputSec?.let { idle ->
                    append(" no-output-for=\"${formatDurationCompact(idle)}\"")
                }
                append(" t=\"$timestamp\">\n")
                appendTaskMotivation(current.originalMotivation, current.intention, current.taskBasis)
                if (!current.outputFile.isNullOrBlank()) {
                    append("<output-file>${escapeXmlText(current.outputFile)}</output-file>\n")
                }
                val output = current.recentOutput?.takeIf { it.isNotBlank() }
                if (output != null) {
                    append("<recent-output>\n")
                    append(escapeXmlText(output))
                    if (!output.endsWith('\n')) append('\n')
                    append("</recent-output>\n")
                }
                append("</runtime-event>")
            }

            is RuntimeEventPayload.Raw -> buildString {
                append("<runtime-event type=\"${escapeXmlAttr(current.type)}\" t=\"$timestamp\">\n")
                if (current.body.isNotEmpty()) {
                    append(escapeXmlText(current.body))
                    if (!current.body.endsWith('\n')) append('\n')
                }
                append("</runtime-event>")
            }
        }
    }
}

internal object RuntimeEventCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(payload: RuntimeEventPayload): String = when (payload) {
        is RuntimeEventPayload.TaskStillRunning ->
            json.encodeToString(RuntimeEventPayload.TaskStillRunning.serializer(), payload)

        is RuntimeEventPayload.Raw -> payload.body
    }

    fun decode(type: String, raw: String): RuntimeEventPayload = when (type) {
        RuntimeEventPayload.TaskStillRunning.TYPE -> runCatching {
            json.decodeFromString(RuntimeEventPayload.TaskStillRunning.serializer(), raw)
        }.getOrElse { RuntimeEventPayload.Raw(type, raw) }

        else -> RuntimeEventPayload.Raw(type, raw)
    }
}

private val RUNTIME_EVENT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

private fun formatTimestamp(instant: Instant, zone: ZoneId): String {
    val javaInstant = java.time.Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong())
    return RUNTIME_EVENT_TIME_FORMAT.format(javaInstant.atZone(zone))
}

internal fun formatDurationCompact(totalSeconds: Long): String {
    val clamped = totalSeconds.coerceAtLeast(0L)
    val hours = clamped / 3600
    val minutes = (clamped % 3600) / 60
    val seconds = clamped % 60
    return buildString {
        if (hours > 0) append("${hours}h")
        if (minutes > 0) append("${minutes}m")
        if (seconds > 0 || isEmpty()) append("${seconds}s")
    }
}
