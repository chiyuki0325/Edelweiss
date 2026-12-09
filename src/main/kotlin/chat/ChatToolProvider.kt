package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.config.ChatConfig

/** 装配单个聊天会话的工具列表时传给 [ChatToolProvider] 的上下文。 */
data class ChatToolContext(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
)

/**
 * 按单个聊天会话的配置和平台能力装配该会话可用的工具列表。
 *
 * 接口放在 `chat` 包由 `tools` 包实现，保持 `tools -> chat -> agent/adapter` 的单向依赖。
 */
fun interface ChatToolProvider {
    fun createTools(context: ChatToolContext): List<AgentTool>
}
