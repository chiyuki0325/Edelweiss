package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.config.HumanLikenessConfig
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.util.escapeXmlText
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
 * 通过 [SendMessageHook.afterSend]记录每次成功发送的原始文本特征与人设词频次
 * 在下次模型调用的尾部提示词中渲染 `<human-likeness>` 区块，
 * 以温和反馈引导模型说话更自然，不做硬拦截。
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

    private var scriptFeedback = emptyList<ScriptFeedback>()
    private var delivered = emptyList<String>()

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

    // 压缩可能丢弃已渲染的快照，等请求使用尾部提示词时才消费这批反馈。
    override suspend fun beforeLlmCall(call: LlmCall, attempt: Int): LlmCall {
        if (attempt == 0) synchronized(this) {
            val last = call.input.lastOrNull() as? JsonObject
            val blocks = last?.get("content") as? JsonArray
            val tail = if (last?.get("role") == JsonPrimitive("developer")) {
                ((blocks?.lastOrNull() as? JsonObject)?.get("text") as? JsonPrimitive)?.content
            } else null
            delivered = scriptFeedback.filter { tail?.contains(it.xml()) == true }.map { it.script }
            scriptFeedback = emptyList()
        }
        return call
    }

    @Synchronized
    override fun stepExt(toolExt: Map<String, JsonObject>): JsonObject? {
        val hits = buildJsonObject {
            for ((callId, fields) in toolExt) fields["userscript_hits"]?.let { put(callId, it) }
        }
        if (hits.isEmpty() && delivered.isEmpty()) return null
        return buildJsonObject {
            if (hits.isNotEmpty()) put("userscript_hits", hits)
            if (delivered.isNotEmpty()) put("userscript_feedback", Json.encodeToJsonElement(delivered))
        }
    }

    @Synchronized
    fun clear() {
        recent.clear()
        delivered = emptyList()
        scriptFeedback = emptyList()
    }

    @Synchronized
    private fun record(message: ScriptMessage): List<ScriptMessage>? {
        if (recent.size >= windowSize) recent.removeFirst()
        recent.addLast(MessageAssessment(
            message = message,
            features = assessHumanLikeness(message.text, config).toSet(),
            personaWordCounts = countPersonaWords(message.text, config.reducePersonaWords.keys),
        ))
        scriptFeedback = emptyList()
        return if (config.userScripts.isEmpty()) null else recent.map { it.message }
    }

    /** 内置特征按窗口统计，脚本反馈只随下一次尾部提示词送出。 */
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
