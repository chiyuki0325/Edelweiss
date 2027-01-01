package ink.chyk.edelweiss.chat.prompt

import ink.chyk.edelweiss.agent.BackgroundTaskCompleted
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.chat.ChatTrigger
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant

internal fun renderPrimaryTrailingPrompt(
    prompts: PromptRenderer,
    reasons: List<RunTrigger>,
    now: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    // TODO: 引入 Gate In 后，重新评估本步同类唤醒原因只提示一次、隐去具体 ID 的做法，
    // 以及是否需要把唤醒原因写入 Session。
    return prompts.renderVerbatim(
        templateName = "primary-trailing.peb.md",
        variables = mapOf(
            "timeNow" to formatTrailingTime(now, zone),
            "isMentioned" to reasons.any { it is ChatTrigger.Message && it.isMentioned },
            "isReplied" to reasons.any { it is ChatTrigger.Message && it.isReplied },
            "taskCompleted" to reasons.any { it is BackgroundTaskCompleted },
            "mailReceived" to reasons.any { it is AgentMessageArrived },
        ),
    )
}

private fun formatTrailingTime(instant: Instant, zone: ZoneId): String {
    val javaInstant = java.time.Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong())
    return TRAILING_TIMESTAMP_FORMAT.format(javaInstant.atZone(zone))
}

private val TRAILING_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss xxx")
