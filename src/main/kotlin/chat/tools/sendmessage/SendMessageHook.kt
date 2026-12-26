package ink.chyk.edelweiss.chat.tools.sendmessage

import ink.chyk.edelweiss.adapter.MessageId
import ink.chyk.edelweiss.agent.TemporaryStates
import kotlinx.serialization.json.JsonObject

/** 单次发送或编辑交给各个 [SendMessageHook] 审查或记录的上下文。 */
data class SendMessageContext(
    val text: String,
    val replyToMessageId: String?,
    val hasAttachments: Boolean,
    val hasAssignedWork: Boolean,
    val canReact: Boolean,
    /** 本次运行期间的临时状态；各 guard 的「单次运行最多拦一次」标记写在这里。 */
    val states: TemporaryStates,
    val editingMessageId: MessageId? = null,
) {
    /** 本 Guard 是否在本次运行里已经拦截过一次。 */
    fun wasFlagged(key: String): Boolean = states[key] == true

    /** 记下「本次运行已经拦过一次」；随运行结束一起失效。 */
    fun flag(key: String) {
        states[key] = true
    }
}

/** 发送前钩子的判定结果。 */
sealed interface SendMessageDecision {
    data object Allow : SendMessageDecision

    /** 拦截本次发送，把 [message] 作为纯文本工具错误结果返回给模型要求改写。 */
    data class Reject(val message: String) : SendMessageDecision
}

/**
 * `send_message` 的可插拔扩展钩子。
 *
 * 长度限制、System One 防御性写作审稿以及后续的 `<human-likeness>` 滑动窗口
 * 均通过实现本接口接入，避免把具体规则写死在工具主体中。
 */
interface SendMessageHook {
    suspend fun beforeSend(context: SendMessageContext): SendMessageDecision = SendMessageDecision.Allow

    suspend fun afterSend(context: SendMessageContext, messageId: MessageId): JsonObject? = null
}
