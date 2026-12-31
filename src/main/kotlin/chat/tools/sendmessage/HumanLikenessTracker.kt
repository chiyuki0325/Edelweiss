package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.ObserveDecision
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.config.HumanLikenessConfig
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.util.escapeXmlText
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * 可检测的「非人类聊天格式」启发式特征。
 *
 * 该组规则与滑动窗口软反馈机制设计来自 https://github.com/Menci/Cahciua
 */
enum class HumanLikenessFeature(
    val xmlName: String,
    val description: String,
) {
    TRAILING_PERIOD(
        xmlName = "trailing-period",
        description = "Ended with a full stop.",
    ),
    DENSE_CLAUSE_PUNCTUATION(
        xmlName = "dense-clause-punctuation",
        description = "Packed a short message with multiple clause punctuation marks instead of using a space or a bare clause.",
    ),
    MULTIPLE_MARKDOWN_BOLD(
        xmlName = "multiple-markdown-bold",
        description = "Used more than one Markdown bold span.",
    ),
    MARKDOWN_LIST(
        xmlName = "markdown-list",
        description = "Used a Markdown list.",
    ),
    MARKDOWN_HEADER(
        xmlName = "markdown-header",
        description = "Used a Markdown header.",
    ),
    NEWLINE(
        xmlName = "newline",
        description = "Used a newline.",
    ),
}

/** 对单条成功发出的 `send_message` 原始文本执行拟人化格式特征检测。 */
fun assessHumanLikeness(
    text: String,
    config: HumanLikenessConfig = HumanLikenessConfig(),
): List<HumanLikenessFeature> = buildList {
    if (config.trailingPeriod && hasTrailingPeriod(text)) add(HumanLikenessFeature.TRAILING_PERIOD)
    if (config.denseClausePunctuation && hasDenseClausePunctuation(text)) {
        add(HumanLikenessFeature.DENSE_CLAUSE_PUNCTUATION)
    }
    if (config.multipleMarkdownBold && MARKDOWN_BOLD_REGEX.findAll(text).take(2).count() > 1) {
        add(HumanLikenessFeature.MULTIPLE_MARKDOWN_BOLD)
    }
    if (config.markdownList && MARKDOWN_LIST_REGEX.containsMatchIn(text)) {
        add(HumanLikenessFeature.MARKDOWN_LIST)
    }
    if (config.markdownHeader && MARKDOWN_HEADER_REGEX.containsMatchIn(text)) {
        add(HumanLikenessFeature.MARKDOWN_HEADER)
    }
    if (config.newline && NEWLINE_REGEX.containsMatchIn(text)) {
        add(HumanLikenessFeature.NEWLINE)
    }
}

/**
 * 纯内存的最近 [windowSize] 条 `send_message` 拟人化软反馈追踪器。
 *
 * 成功发送后记录特征，下一次观察结束时将反馈作为 developer 消息追加到 Session。
 */
class HumanLikenessTracker(
    private val config: HumanLikenessConfig,
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val jsBridge: JsBridgeClient? = null,
) : SendMessageHook, AgentHook {
    init {
        require(config.userScripts.isEmpty() || jsBridge != null) { "humanLikeness.userScripts 需要配置 jsBridge" }
        require(windowSize > 0) { "windowSize must be positive" }
    }

    @Serializable
    private data class ScriptMessage(
        val text: String,
        val hasAssignedWork: Boolean,
        val hasAttachments: Boolean,
        val replyToMessageId: String?,
    )

    private data class MessageAssessment(
        val message: ScriptMessage,
        val features: Set<HumanLikenessFeature>,
        val personaWordCounts: Map<String, Int>,
    )

    private val recent = ArrayDeque<MessageAssessment>(windowSize)

    @Serializable
    private data class ScriptFeedback(val script: String, val feedback: String) {
        fun xml() = "<feature>${escapeXmlText(feedback)}</feature>"
    }

    private var changed = false
    private var scriptFeedback = emptyList<ScriptFeedback>()

    override suspend fun afterSend(context: SendMessageContext, messageId: MessageId): JsonObject? {
        val message = ScriptMessage(context.text, context.hasAssignedWork, context.hasAttachments, context.replyToMessageId)
        val window = record(message) ?: return null
        val params = buildJsonObject {
            put("scripts", Json.encodeToJsonElement(config.userScripts))
            put("messages", Json.encodeToJsonElement(window))
        }
        val result = withTimeoutOrNull(2_000) {
            requireNotNull(jsBridge).call("userscript", "assess", params)
        } ?: error("UserScript assessment timed out")
        val feedback = Json.decodeFromJsonElement<List<ScriptFeedback>>(result)
        synchronized(this) {
            // 等待 RPC 时可能已经有新消息发出，或会话已清空窗口。
            if (recent.lastOrNull()?.message === message) scriptFeedback = feedback
        }
        if (feedback.isEmpty()) return null
        return buildJsonObject { put("userscript_hits", Json.encodeToJsonElement(feedback.map { it.script })) }
    }

    @Synchronized
    fun clear() {
        changed = false
        recent.clear()
        scriptFeedback = emptyList()
    }

    @Synchronized
    private fun record(message: ScriptMessage): List<ScriptMessage>? {
        changed = true
        if (recent.size >= windowSize) recent.removeFirst()
        recent.addLast(MessageAssessment(
            message = message,
            features = assessHumanLikeness(message.text, config).toSet(),
            personaWordCounts = countPersonaWords(message.text, config.reducePersonaWords.keys),
        ))
        scriptFeedback = emptyList()
        return if (config.userScripts.isEmpty()) null else recent.map { it.message }
    }

    override suspend fun afterObserve(session: Session): ObserveDecision {
        val (last, feedback) = synchronized(this) {
            if (!changed) return ObserveDecision.CONTINUE
            recent.last() to renderXml()
        }
        if (feedback != null) session.append(ModelItem.of(inputMessage("developer", feedback)))
        synchronized(this) {
            if (recent.lastOrNull() === last) changed = false
        }
        return ObserveDecision.CONTINUE
    }

    private fun renderXml(): String? {
        if (recent.isEmpty()) return null
        val checkedCount = recent.size

        val featureCounts = HumanLikenessFeature.entries.mapNotNull { feature ->
            val count = recent.count { feature in it.features }
            if (count > 0) feature to count else null
        }
        val personaAlerts = config.reducePersonaWords.entries.mapNotNull { (word, threshold) ->
            if (threshold <= 0) return@mapNotNull null
            val count = recent.sumOf { it.personaWordCounts[word] ?: 0 }
            if (count >= threshold) word to count else null
        }
        val feedback = scriptFeedback
        if (featureCounts.isEmpty() && personaAlerts.isEmpty() && feedback.isEmpty()) return null

        return buildString {
            append("<human-likeness checked-count=\"")
            append(checkedCount)
            append("\" window-size=\"")
            append(windowSize)
            append("\">\n")
            for (item in feedback.distinctBy { it.feedback }) appendLine(item.xml())
            for ((feature, count) in featureCounts) {
                append("<feature name=\"")
                append(feature.xmlName)
                append("\" count=\"")
                append(count)
                append("\">")
                append(feature.description)
                append(" Appeared in ")
                append(count)
                append(" of your recent ")
                append(checkedCount)
                append(" send_message messages.</feature>\n")
            }
            for ((word, count) in personaAlerts) {
                append("<feature>Used “")
                append(escapeXmlText(word))
                append("” ")
                append(count)
                append(" times across your recent ")
                append(checkedCount)
                append(" messages. This persona word may make you sound like you are performing rigidly (\"卖人设\") instead of participating in the chat. Keep the character tone but reduce usage.</feature>\n")
            }
            append("<guidance>If those patterns were intentional, do not follow this rigidly. If you agree with the critique, try to sound a bit more natural in your next messages.</guidance>\n")
            append("</human-likeness>")
        }
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 5
    }
}

private const val SHORT_MESSAGE_CHAR_LIMIT = 32
private const val DENSE_CLAUSE_PUNCTUATION_THRESHOLD = 2

private val TRAILING_ELLIPSIS_REGEX = Regex("\\.{2,}$")
private val MARKDOWN_BOLD_REGEX = Regex("""(?<!\\)(\*\*|__)(?=\S)([\s\S]*?\S)\1""")
private val MARKDOWN_LIST_REGEX = Regex("""(?:^|\r?\n)[ \t]{0,3}(?:[-+*][ \t]+\S|\d+[.)][ \t]+\S)""")
private val MARKDOWN_HEADER_REGEX = Regex("""(?:^|\r?\n)#{1,6}[ \t]+\S""")
private val NEWLINE_REGEX = Regex("""\r?\n""")
private val CLAUSE_PUNCTUATION_REGEX = Regex("""[，,、；;：:]""")

private fun hasTrailingPeriod(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.endsWith('。')) return true
    return trimmed.endsWith('.') && !TRAILING_ELLIPSIS_REGEX.containsMatchIn(trimmed)
}

private fun hasDenseClausePunctuation(text: String): Boolean {
    val trimmed = text.trim()
    val codePoints = trimmed.codePointCount(0, trimmed.length)
    return codePoints <= SHORT_MESSAGE_CHAR_LIMIT &&
        CLAUSE_PUNCTUATION_REGEX.findAll(trimmed).count() >= DENSE_CLAUSE_PUNCTUATION_THRESHOLD
}

private fun countPersonaWords(text: String, words: Set<String>): Map<String, Int> {
    if (words.isEmpty() || text.isEmpty()) return emptyMap()
    val counts = LinkedHashMap<String, Int>()
    for (word in words) {
        if (word.isEmpty()) continue
        var count = 0
        var from = 0
        while (true) {
            val found = text.indexOf(word, startIndex = from)
            if (found < 0) break
            count++
            from = found + word.length
        }
        if (count > 0) {
            counts[word] = count
        }
    }
    return counts
}
