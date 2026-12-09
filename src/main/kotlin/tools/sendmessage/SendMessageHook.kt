package ink.chyk.edelweiss.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.agent.ToolExecutionContext
import ink.chyk.edelweiss.chat.ChatSession

/** 单次 `send_message` 调用交给各个 [SendMessageHook] 审查或记录的上下文。 */
data class SendMessageContext(
    val text: String,
    val replyToMessageId: String?,
    val hasAttachments: Boolean,
    val inFocus: Boolean,
    val canReact: Boolean,
    val session: ChatSession,
    val toolContext: ToolExecutionContext,
)

/** 发送前钩子的判定结果。 */
sealed interface SendMessageDecision {
    data object Allow : SendMessageDecision

    /** 拦截本次发送，把 [message] 作为纯文本工具错误结果返回给模型要求改写。 */
    data class Reject(val message: String) : SendMessageDecision
}

/**
 * `send_message` 的可插拔扩展钩子。
 *
 * 长度限制、口癖审查、System One 防御性写作审稿以及后续的 `<human-likeness>` 滑动窗口
 * 均通过实现本接口接入，避免把具体规则写死在工具主体中。
 */
interface SendMessageHook {
    suspend fun beforeSend(context: SendMessageContext): SendMessageDecision = SendMessageDecision.Allow

    suspend fun afterSend(context: SendMessageContext, messageId: MessageId) {}

    /** 本次 agent 运行结束回到 IDLE 时回调，用于重置「单次运行最多拦一次」类状态。 */
    fun onRunSettled() {}
}
