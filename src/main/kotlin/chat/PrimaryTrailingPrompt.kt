package ink.chyk.edelweiss.chat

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
 *
 * TODO: 后台任务（background tasks）机制尚未实现，后续在此补充活跃后台任务列表渲染。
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
): String {
    val javaInstant = java.time.Instant.ofEpochSecond(now.epochSeconds, now.nanosecondsOfSecond.toLong())
    val timeNow = TRAILING_TIMESTAMP_FORMAT.format(javaInstant.atZone(zone))
    val requireStaySilent = toolChoice == ToolChoice.FORCE || toolChoice == ToolChoice.LOCAL_FORCE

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
        ),
    )
}

private const val PRIMARY_TRAILING_TEMPLATE = "primary-trailing.peb.md"
private val TRAILING_TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
