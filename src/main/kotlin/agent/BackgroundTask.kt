package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant

enum class BackgroundTaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    KILLED,
    INTERRUPTED,
}

/**
 * 一条已落库的后台任务记录。
 *
 * 进入终态后同时作为 [TimedEntry] 参与 [AgentContext] 时间线归并，以 [completedAt] 为排序键，
 * 让任务完成通知按真实完成时刻插入聊天与 step 之间。
 */
data class BackgroundTaskRecord(
    val id: Long,
    val agentId: String,
    val toolName: String,
    val intention: String?,
    val status: BackgroundTaskStatus,
    val startedAt: Instant,
    val completedAt: Instant? = null,
    val finalSummary: String? = null,
    val outputPath: String? = null,
) : TimedEntry {
    override val at: Instant get() = completedAt ?: startedAt

    override fun toMessages(): List<LlmMessage> = listOf(
        LlmMessage.User(listOf(LlmInputContent.Text(renderCompletionXml()))),
    )

    private fun renderCompletionXml(zone: ZoneId = ZoneId.systemDefault()): String {
        val timestamp = formatTimestamp(at, zone)
        val eventType = when (status) {
            BackgroundTaskStatus.COMPLETED -> "task_completed"
            BackgroundTaskStatus.FAILED -> "task_failed"
            BackgroundTaskStatus.KILLED -> "task_killed"
            BackgroundTaskStatus.INTERRUPTED -> "task_interrupted"
            BackgroundTaskStatus.RUNNING -> "task_completed"
        }
        return buildString {
            append(
                "<runtime-event type=\"$eventType\" task-id=\"$id\" tool=\"${escapeXmlAttr(toolName)}\" " +
                    "status=\"${status.name.lowercase()}\" t=\"$timestamp\">\n",
            )
            if (!intention.isNullOrBlank()) {
                append("<intention>${escapeXmlText(intention)}</intention>\n")
            }
            if (!outputPath.isNullOrBlank()) {
                append("<output-file>${escapeXmlText(outputPath)}</output-file>\n")
            }
            val summary = finalSummary.orEmpty()
            append("<final-summary>\n")
            append(escapeXmlText(summary))
            if (summary.isNotEmpty() && !summary.endsWith('\n')) append('\n')
            append("</final-summary>\n")
            append("</runtime-event>")
        }
    }
}

/**
 * 运行中后台任务的只读快照，供尾部提示词渲染 `<active-background-tasks>`。
 *
 * 与持久化的 [BackgroundTaskRecord] 分离：[liveSummary] 每次快照时现取，反映工具当前上报的运行摘要。
 */
data class ActiveBackgroundTask(
    val id: Long,
    val toolName: String,
    val intention: String?,
    val startedAt: Instant,
    val liveSummary: String,
    val outputPath: String? = null,
)

/**
 * 工具与 [BackgroundTaskManager] 之间的轻量进度桥梁。
 *
 * 普通慢工具（如未来的 `web_fetch` / `web_search`）不需要接触它；
 * 长时工具（如 `bash`）通过它上报实时摘要与输出文件路径，让尾部提示词和完成通知都能找到工作区里的输出文件。
 */
class ToolTaskProgress internal constructor() {
    @Volatile
    private var liveSummaryProvider: () -> String = { "" }

    @Volatile
    private var outputPathProvider: () -> String? = { null }

    @Volatile
    private var backgroundedTaskId: Long? = null

    val isBackgrounded: Boolean get() = backgroundedTaskId != null
    val taskId: Long? get() = backgroundedTaskId

    fun setLiveSummary(provider: () -> String) {
        liveSummaryProvider = provider
    }

    fun setOutputPath(provider: () -> String?) {
        outputPathProvider = provider
    }

    internal fun currentLiveSummary(): String = liveSummaryProvider()

    internal fun currentOutputPath(): String? = outputPathProvider()

    internal fun markBackgrounded(id: Long) {
        if (backgroundedTaskId == null) {
            backgroundedTaskId = id
        }
    }
}

private val RUNTIME_EVENT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")

private fun formatTimestamp(instant: Instant, zone: ZoneId): String {
    val javaInstant = java.time.Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong())
    return RUNTIME_EVENT_TIME_FORMAT.format(javaInstant.atZone(zone))
}

private fun escapeXmlAttr(value: String): String = value
    .replace("&", "&amp;")
    .replace("\"", "&quot;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")

private fun escapeXmlText(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
