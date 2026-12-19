package ink.chyk.edelweiss.agent.background

import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.util.escapeXmlAttr
import ink.chyk.edelweiss.util.escapeXmlText
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
 * 进入终态后同时作为 [TimelineEntry] 参与 [AgentContext] 时间线归并，以进入终态时领取的 [seq] 为排序键，
 * 让任务完成通知按进入时间线的顺序插入聊天与 step 之间。
 */
data class BackgroundTaskRecord(
    val id: Long,
    override val seq: Long,
    val agentId: String,
    val toolName: String,
    val intention: String?,
    val status: BackgroundTaskStatus,
    val startedAt: Instant,
    val completedAt: Instant? = null,
    val finalSummary: String? = null,
    val outputPath: String? = null,
) : TimelineEntry {

    override fun toMessages(): List<LlmMessage> = listOf(
        LlmMessage.User(listOf(LlmInputContent.Text(renderCompletionXml()))),
    )

    private fun renderCompletionXml(zone: ZoneId = ZoneId.systemDefault()): String {
        val timestamp = formatTimestamp(completedAt ?: startedAt, zone)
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
 * 工具与 [BackgroundTaskManager] 之间的轻量进度桥梁，作为一种协程上下文元素随执行协程传递。
 *
 * 长时工具（如 `bash`）通过它上报实时摘要与输出文件路径，让尾部提示词和完成通知都能找到工作区里的输出文件。
 *
 * 工具在自己的协程里用 `currentCoroutineContext()[ToolTaskProgress]` 取到它：
 * 只有经由 [BackgroundTaskManager.runOrBackground] 执行的调用才带着这个元素，
 * 直接在 AgentLoop 前台执行的调用取到 null。
 */
class ToolTaskProgress internal constructor() : AbstractCoroutineContextElement(ToolTaskProgress) {
    companion object Key : CoroutineContext.Key<ToolTaskProgress>

    @Volatile
    private var liveSummaryProvider: () -> String = { "" }

    // 后台任务需要给个文件来写输出
    @Volatile
    private var outputPathProvider: () -> String? = { null }

    @Volatile
    private var backgroundedTaskId: Long? = null

    // 是否超出前台时长然后切到后台？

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
