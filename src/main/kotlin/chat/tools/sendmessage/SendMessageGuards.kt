package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.chat.observation.MessageSnapshot
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.llm.SystemOneQuestion
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 限制普通聊天消息的单条字节长度，督促模型把长回复拆成更自然的短消息。
 *
 * 本轮有受托工作、或正文含代码块 / 引用块时自动豁免。
 * 本轮首次按 [maxBytes] 拦截；已经拦过一次后放宽到 1.5 倍，避免模型拆条后略微踩线又被挡回。
 */
class MessageLengthGuard(
    private val maxBytes: Int,
) : SendMessageHook {
    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.hasAssignedWork) return SendMessageDecision.Allow
        if (context.text.contains("```") || BLOCKQUOTE_LINE_REGEX.containsMatchIn(context.text)) {
            return SendMessageDecision.Allow
        }
        val limit = if (context.wasFlagged(FLAGGED)) maxBytes + maxBytes / 2 else maxBytes
        val bytes = context.text.toByteArray(Charsets.UTF_8).size
        if (bytes <= limit) return SendMessageDecision.Allow
        context.flag(FLAGGED)
        if (context.editingMessageId != null) {
            return SendMessageDecision.Reject("编辑内容太长，原消息保持不变。")
        }

        return SendMessageDecision.Reject(
            """
            Rejected: 单条消息太长了，在群聊里会显得刷屏。
            - 需要把事情讲完整时：直接在这一步里拆成 2–3 条短的 send_message 分开发出去（保持当前 still_working 值），每条像平时聊天那样只说一层意思。
            - 如果是日常回应：挑最关键的一两件事自然地说，群友想知道更多的话会主动问你。
            - 闲聊时，如果你只是想重复群里刚说过的话：直接调用 stay_silent。
            """.trimIndent(),
        )
    }

    private companion object {
        const val FLAGGED = "message_length_flagged"
        val BLOCKQUOTE_LINE_REGEX = Regex("^> ", RegexOption.MULTILINE)
    }
}

/**
 * 关键字门控命中后调用 [SystemOneClient] 审查草稿是否包含防御性写作或没人问的硬纠正。
 *
 * 主要针对 GPT 系列模型的防御性写作（「东坡语法」，如「仅凭这些还不能……」「但这不代表……」）。
 * 审查走 fail-open（接口失败或超时直接放行），单次运行最多拦截一次，本轮有受托工作时跳过。
 */
class DefensiveWritingGuard(
    private val systemOne: SystemOneClient,
    private val readMessages: suspend (replyToMessageId: String?, limit: Int) -> List<MessageSnapshot>,
) : SendMessageHook {
    override suspend fun beforeSend(context: SendMessageContext): SendMessageDecision {
        if (context.hasAssignedWork || context.wasFlagged(FLAGGED)) return SendMessageDecision.Allow
        if (!GATE_REGEX.containsMatchIn(context.text)) return SendMessageDecision.Allow

        val reviewContext = readMessages(context.editingMessageId ?: context.replyToMessageId, CONTEXT_MESSAGE_LIMIT)
            .mapNotNull { it.content.plainText().trim().take(CONTEXT_TEXT_LIMIT).takeIf(String::isNotEmpty) }
            .joinToString("\n")
            .takeIf(String::isNotEmpty)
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
        context.flag(FLAGGED)

        if (context.editingMessageId != null) {
            val reason = if (isUninvited) "可能在纠正没人提出的说法" else "可能包含多余的免责声明"
            return SendMessageDecision.Reject("编辑内容${reason}，原消息保持不变。")
        }
        return if (isUninvited) {
            SendMessageDecision.Reject(buildUninvitedRejection(context.canReact, context.replyToMessageId))
        } else {
            SendMessageDecision.Reject(buildDefensiveRejection(context.canReact, context.replyToMessageId))
        }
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
        const val FLAGGED = "defensive_writing_flagged"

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
    // TODO：replyTo 已还原为平台原始 ID。接入同时使用短 ID 和表情回应的平台时，
    // 这里的反馈应保留模型传入的短 ID，避免把长 ID 带回上下文。
    val target = if (replyTo != null) "消息 $replyTo" else "聊天上下文里对应的消息"
    "用 react_message 给${target}贴一个符合语气的表情（或者调用 stay_silent）。"
} else {
    silentHint
}
