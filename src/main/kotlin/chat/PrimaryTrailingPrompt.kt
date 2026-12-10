package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.ActiveBackgroundTask
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant

/**
 * 渲染主聊天 agent 每次 step 末尾追加的尾部提示词（`primary-trailing.peb.md`）。
 *
 * 仅在每次 `snapshot()` 时动态拼在消息列表末尾，
 * 不落盘也不破坏前方上下文的 KV 缓存。
 */
internal fun renderPrimaryTrailingPrompt(
    now: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
    toolChoice: ToolChoice? = null,
    isInterrupted: Boolean = false,
    isMentioned: Boolean = false,
    isReplied: Boolean = false,
    isAssociatedChannelPost: Boolean = false,
    humanLikenessXml: String? = null,
    activeBackgroundTasks: List<ActiveBackgroundTask> = emptyList(),
): String {
    val timeNow = formatTrailingTime(now, zone)
    val requireStaySilent = toolChoice == ToolChoice.FORCE || toolChoice == ToolChoice.LOCAL_FORCE
    val backgroundTasksXml = renderActiveBackgroundTasksXml(activeBackgroundTasks, zone)

    return PromptRenderer.render(
        templateName = PRIMARY_TRAILING_TEMPLATE,
        variables = mapOf(
            "timeNow" to timeNow,
            "requireStaySilent" to requireStaySilent,
            "isInterrupted" to isInterrupted,
            "isMentioned" to isMentioned,
            "isReplied" to isReplied,
            "isAssociatedChannelPost" to isAssociatedChannelPost,
            "humanLikenessXml" to humanLikenessXml.orEmpty(),
            "backgroundTasksXml" to backgroundTasksXml,
        ),
    )
}

private fun renderActiveBackgroundTasksXml(
    tasks: List<ActiveBackgroundTask>,
    zone: ZoneId,
): String {
    if (tasks.isEmpty()) return ""
    return buildString {
        append("<active-background-tasks>\n")
        for (task in tasks) {
            val startedAt = formatTrailingTime(task.startedAt, zone)
            append("<task id=\"${task.id}\" tool=\"${escapeXmlAttr(task.toolName)}\" started-at=\"$startedAt\">\n")
            if (!task.intention.isNullOrBlank()) {
                append("<intention>${escapeXmlText(task.intention)}</intention>\n")
            }
            if (!task.outputPath.isNullOrBlank()) {
                append("<output-file>${escapeXmlText(task.outputPath)}</output-file>\n")
            }
            if (task.liveSummary.isNotBlank()) {
                append("<live-summary>\n")
                append(escapeXmlText(task.liveSummary))
                if (!task.liveSummary.endsWith('\n')) append('\n')
                append("</live-summary>\n")
            }
            append("</task>\n")
        }
        append("</active-background-tasks>")
    }
}

private fun formatTrailingTime(instant: Instant, zone: ZoneId): String {
    val javaInstant = java.time.Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong())
    return TRAILING_TIMESTAMP_FORMAT.format(javaInstant.atZone(zone))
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

private const val PRIMARY_TRAILING_TEMPLATE = "primary-trailing.peb.md"
private val TRAILING_TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
