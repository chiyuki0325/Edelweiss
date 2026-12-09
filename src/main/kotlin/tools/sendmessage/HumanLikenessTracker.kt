package ink.chyk.edelweiss.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.config.HumanLikenessConfig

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
 * 通过 [SendMessageHook.afterSend]记录每次成功发送的原始文本特征与人设词频次
 * 在下次模型调用的尾部提示词中渲染 `<human-likeness>` 区块，
 * 以温和反馈引导模型说话更自然，不做硬拦截。
 */
class HumanLikenessTracker(
    private val config: HumanLikenessConfig,
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
) : SendMessageHook {
    init {
        require(windowSize > 0) { "windowSize must be positive" }
    }

    private data class MessageAssessment(
        val features: Set<HumanLikenessFeature>,
        val personaWordCounts: Map<String, Int>,
    )

    private val recent = ArrayDeque<MessageAssessment>(windowSize)

    override suspend fun afterSend(context: SendMessageContext, messageId: MessageId) {
        record(context.text)
    }

    @Synchronized
    fun clear() {
        recent.clear()
    }

    @Synchronized
    fun record(text: String) {
        val assessment = MessageAssessment(
            features = assessHumanLikeness(text, config).toSet(),
            personaWordCounts = countPersonaWords(text, config.reducePersonaWords.keys),
        )
        if (recent.size >= windowSize) {
            recent.removeFirst()
        }
        recent.addLast(assessment)
    }

    /** 汇总当前滑动窗口内命中的特征与超频人设词；全部未命中或窗口为空时返回 null。 */
    @Synchronized
    fun renderXml(): String? {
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
        if (featureCounts.isEmpty() && personaAlerts.isEmpty()) return null

        return buildString {
            append("<human-likeness checked-count=\"")
            append(checkedCount)
            append("\" window-size=\"")
            append(windowSize)
            append("\">\n")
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

private fun escapeXmlText(text: String): String = buildString(text.length) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}
