package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.adapter.models.ChatEvent as PlatformChatEvent

/**
 * AgentLoop 之间传递的消息。
 *
 * 聊天 loop 和图片识别 loop 没有类型上的区别，它们只是收到不同消息、进入不同状态。
 * 后续接入 LLM 调度后，模型产生的工具调用、子代理结果和取消请求也会扩展成这里的新消息。
 */
sealed interface AgentMessage {
    /** 一条来自聊天平台的事件，聊天 loop 收到后并入该聊天的外部世界。 */
    data class ChatEvent(val event: PlatformChatEvent) : AgentMessage

    /** 让一个子 loop 读取图片；图片识别 loop 由父 loop 按这张图片派生。 */
    data class ReadImage(val imageId: String) : AgentMessage

    /** 子 loop 把处理结果发回父 loop。 */
    data class ChildResult(val from: AgentLoop, val content: String) : AgentMessage

    /** 结束当前任务，loop 回到空闲状态并继续等待消息。 */
    data object Stop : AgentMessage
}
