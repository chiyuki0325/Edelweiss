package ink.chyk.edelweiss.tools.sendmessage

import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.llm.SystemOneQuestion
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.IntermediateContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 限制普通聊天消息的单条字节长度，督促模型把长回复拆成更自然的短消息。
 *
 * 处于 focus 模式、或正文含代码块 / 引用块时自动豁免。
 */
class MessageLengthGuard(
    private val maxBytes: Int,
) : SendMessageHook {
    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.inFocus) return SendMessageDecision.Allow
        if (context.text.contains("```") || BLOCKQUOTE_LINE_REGEX.containsMatchIn(context.text)) {
            return SendMessageDecision.Allow
        }
        val bytes = context.text.toByteArray(Charsets.UTF_8).size
        if (bytes <= maxBytes) return SendMessageDecision.Allow

        return SendMessageDecision.Reject(
            """
            Rejected: message is too long ($bytes bytes > $maxBytes bytes).
            Shorten the message or split it into multiple messages (pass still_working: true until the last part).
            If you need to quote a large block of text verbatim, wrap it in a blockquote (> ) or code block (```).
            """.trimIndent(),
        )
    }

    private companion object {
        val BLOCKQUOTE_LINE_REGEX = Regex("^> ", RegexOption.MULTILINE)
    }
}

/**
 * 拦截含「确实」的草稿（单次运行最多拦一次，focus 期间跳过）。
 *
 * 主要针对 DeepSeek V4 Preview 模型高频发送「确实」的口癖（类似 Gemini 2.5 Pro / 3 系列的「极其」）。
 */
class QueshiGuard : SendMessageHook {
    @Volatile
    private var flaggedThisRun = false

    override fun onRunSettled() {
        flaggedThisRun = false
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.inFocus || flaggedThisRun || !context.text.contains("确实")) return SendMessageDecision.Allow
        flaggedThisRun = true

        val ackOption = acknowledgementOnlyHint(
            canReact = context.canReact,
            replyTo = context.replyToMessageId,
            silentHint = "不要再发另一条纯附和的文字消息，直接调用 stay_silent。",
        )
        return SendMessageDecision.Reject(
            """
            Rejected: 草稿里包含了「确实」，发送前需要先确认是否有必要说这句话。
            - 如果草稿里有新的实质信息：只去掉附和/认同的措辞，保留原本的观点、理由、纠正、建议或问题，用 send_message 重发。
            - 如果只是单纯附和、没有新信息：$ackOption
            """.trimIndent(),
        )
    }
}

/**
 * 拦截独立成句的「我认 / 认栽」消极摊牌让步（单次运行最多拦一次，focus 期间跳过）。
 *
 * 主要针对 Opus 4.6 / DeepSeek 0731 把「我认」当口头禅的习惯。正则要求后面紧跟标点或结尾、
 * 前面不能是「不」，避免把「我认为」「我认识」「我认同」「我认可」「我认真」「我认出」「我认定」等正常词误判成口癖。
 */
class ConcessionGuard : SendMessageHook {
    @Volatile
    private var flaggedThisRun = false

    override fun onRunSettled() {
        flaggedThisRun = false
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.inFocus || flaggedThisRun || !CONCESSION_REGEX.containsMatchIn(context.text)) {
            return SendMessageDecision.Allow
        }
        flaggedThisRun = true

        val ackOption = acknowledgementOnlyHint(
            canReact = context.canReact,
            replyTo = context.replyToMessageId,
            silentHint = "修改表达方式，或直接调用 stay_silent。",
        )
        return SendMessageDecision.Reject(
            """
            Rejected: 草稿里使用了「我认」的消极摊牌式让步，容易表达出一种「反正我就是个 bot，爱咋咋地」的拒绝沟通态度，通常令人厌烦。
            - 如果还有实质内容要说：改为更积极自然的态度，具体说出承认的点或自己的观点，再用 send_message 重发。
            - 如果只是单纯让步、没有别的话要补充：$ackOption
            """.trimIndent(),
        )
    }

    private companion object {
        val CONCESSION_REGEX = Regex(
            """(?<!不)(?:我认(?:栽|了)?|认栽了?)(?=[\s，。！？!?、；;：:…~～）」』”’"'》]|$)""",
        )
    }
}

/**
 * 拦截「不是…而是…」「是…不是…」「不是…是…」固定对比模板（单次运行最多拦一次，focus 期间跳过）。
 *
 * 绝大多数 LLM 都容易高频产出这类固定转折句式，常见于无意义的铺垫。
 */
class RigidContrastGuard : SendMessageHook {
    @Volatile
    private var flaggedThisRun = false

    override fun onRunSettled() {
        flaggedThisRun = false
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.inFocus || flaggedThisRun || !RIGID_CONTRAST_REGEX.containsMatchIn(context.text)) {
            return SendMessageDecision.Allow
        }
        flaggedThisRun = true

        return SendMessageDecision.Reject(
            """
            Rejected: 草稿里使用了「不是…而是…」「是…不是…」或「不是…是…」的固定对比模板，容易带出无意义的转折。
            请不要套用这类模板，重新组织表达后通过 send_message 发送：如果对比确实有意义就换种更自然的说法，没有意义则直接去掉转折。
            """.trimIndent(),
        )
    }

    private companion object {
        val RIGID_CONTRAST_REGEX = Regex(
            """(?:不是[\s\S]{1,20}?(?:而是|(?<![不而])是)|(?<!不)是[\s\S]{1,20}?不是)""",
        )
    }
}

/**
 * 关键字门控命中后调用 [SystemOneClient] 审查草稿是否包含防御性写作或没人问的硬纠正。
 *
 * 主要针对 GPT 系列模型的防御性写作（「东坡语法」，如「仅凭这些还不能……」「但这不代表……」）。
 * 审查走 fail-open（接口失败或超时直接放行），单次运行最多拦截一次，focus 期间跳过。
 */
class DefensiveWritingGuard(
    private val systemOne: SystemOneClient,
) : SendMessageHook {
    @Volatile
    private var flaggedThisRun = false

    override fun onRunSettled() {
        flaggedThisRun = false
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.inFocus || flaggedThisRun) return SendMessageDecision.Allow
        if (!GATE_REGEX.containsMatchIn(context.text)) return SendMessageDecision.Allow

        val reviewContext = selectReviewContext(context.session.current, context.replyToMessageId)
        val defensiveInstructions = if (reviewContext != null) {
            "$DEFENSIVE_WRITING_INSTRUCTIONS\n\n$DRAFT_ONLY_INSTRUCTIONS"
        } else {
            DEFENSIVE_WRITING_INSTRUCTIONS
        }
        val questions = buildMap {
            put(QUESTION_DEFENSIVE, SystemOneQuestion.Noul(defensiveInstructions))
            if (reviewContext != null) {
                put(QUESTION_UNINVITED, SystemOneQuestion.Noul(UNINVITED_REPLY_INSTRUCTIONS))
            }
        }
        val state = if (reviewContext != null) {
            buildJsonObject {
                put("context", reviewContext)
                put("draft", context.text)
            }
        } else {
            JsonPrimitive(context.text)
        }

        val result = systemOne.queryOrNull(state, questions) ?: return SendMessageDecision.Allow
        val threshold = systemOne.config.threshold
        val isUninvited = reviewContext != null && result.exceedsThreshold(QUESTION_UNINVITED, threshold)
        val isDefensive = result.exceedsThreshold(QUESTION_DEFENSIVE, threshold)
        if (!isUninvited && !isDefensive) return SendMessageDecision.Allow
        flaggedThisRun = true

        return if (isUninvited) {
            SendMessageDecision.Reject(buildUninvitedRejection(context.canReact, context.replyToMessageId))
        } else {
            SendMessageDecision.Reject(buildDefensiveRejection(context.canReact, context.replyToMessageId))
        }
    }

    private fun selectReviewContext(
        intermediate: IntermediateContext,
        replyToMessageId: String?,
    ): String? {
        val candidates = if (replyToMessageId != null) {
            intermediate.nodes
                .filterIsInstance<ContextNode.Message>()
                .filter { it.deletedAt == null && it.message.messageId == replyToMessageId }
                .takeLast(1)
        } else {
            intermediate.nodes
                .filterIsInstance<ContextNode.Message>()
                .filter { it.deletedAt == null && !it.message.isMyself && !it.message.isSelfSent }
                .takeLast(CONTEXT_MESSAGE_LIMIT)
        }
        val joined = candidates
            .mapNotNull { node -> node.message.content.plainText().trim().take(CONTEXT_TEXT_LIMIT).takeIf { it.isNotEmpty() } }
            .joinToString("\n")
        return joined.takeIf { it.isNotEmpty() }
    }

    private fun buildUninvitedRejection(canReact: Boolean, replyTo: String?): String {
        val ackOption = acknowledgementOnlyHint(
            canReact = canReact,
            replyTo = replyTo,
            silentHint = "如果没有相关内容可补充，直接调用 stay_silent。",
        )
        return """
            Rejected: 这条草稿可能在回答没人问的问题，或纠正没人提出的说法。
            它可能包含防御性表达习惯：擅自假设对方提出了不存在的反驳，并追加「仅凭这些还不能……」「但这不代表……」一类叠甲式说明。
            - 如果有话想接：先把原稿放下，重新看看上下文里对方是在提问还是只想分享，直接顺着对方的话自然接下去，用 send_message 重发。
            - 如果你唯一想说的就是原稿里那句没人问的纠正：$ackOption
        """.trimIndent()
    }

    private fun buildDefensiveRejection(canReact: Boolean, replyTo: String?): String {
        val ackOption = acknowledgementOnlyHint(
            canReact = canReact,
            replyTo = replyTo,
            silentHint = "如果整条消息都在给用户挑刺或叠甲，直接调用 stay_silent 即可。",
        )
        return """
            Rejected: 这条草稿可能包含 GPT 式防御性写作（擅自假设对方提出了不存在的反驳，并追加「仅凭这些还不能……」「但这不代表……」一类叠甲式说明）。
            - 如果原稿有实质信息量：重新检查上下文，只删掉凭空预设的辩驳和不必要的免责声明，保留有效信息，再用自然的表达通过 send_message 重发（不要为了规避检测而替换关键词，也不要把有信息量的整条回复删掉）。
            - 如果整条内容都在挑刺或叠甲：$ackOption
        """.trimIndent()
    }

    private companion object {
        const val QUESTION_DEFENSIVE = "is_defensive_writing"
        const val QUESTION_UNINVITED = "is_uninvited_reply"
        const val CONTEXT_MESSAGE_LIMIT = 3
        const val CONTEXT_TEXT_LIMIT = 2_000

        val GATE_REGEX = Regex("[不但仅凭只尚却]|无法|更准确")

        const val DEFENSIVE_WRITING_INSTRUCTIONS =
            "Does this GPT response contain defensive writing?\n" +
                "Examples: “But it doesn’t mean that …”, “But I can’t claim that …”, “We cannot deduct the result that …”"

        const val DRAFT_ONLY_INSTRUCTIONS =
            "Judge the wording of draft only. Do not use context to excuse or penalize its wording."

        const val UNINVITED_REPLY_INSTRUCTIONS =
            "结合context，这条draft是否在回答一个没人问、也没必要主动回答的问题，或纠正一个没人提出、也不妨碍交流的判断？\n\n" +
                "如果草稿无视context分享的内容，自顾自地开始纠正、考证或告诫，答是。\n" +
                "如果草稿在回答实际问题，或自然地接住了对方分享的内容，答否。"
    }
}

private fun acknowledgementOnlyHint(
    canReact: Boolean,
    replyTo: String?,
    silentHint: String,
): String = if (canReact) {
    val target = if (replyTo != null) "消息 $replyTo" else "聊天上下文里对应的消息"
    "用 react_message 给${target}贴一个符合语气的表情（或者调用 stay_silent）。"
} else {
    silentHint
}
