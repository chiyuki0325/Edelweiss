package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.chat.ChatToolContext
import ink.chyk.edelweiss.chat.ChatToolProvider

/**
 * 按 [ChatToolContext] 中的聊天配置与适配器能力，装配单个聊天会话的工具列表。
 */
class ChatToolFactory : ChatToolProvider {
    override fun createTools(context: ChatToolContext): List<AgentTool> = buildList {
        val toolsConfig = context.chatConfig.tools
        add(
            if (toolsConfig.staySilent.recordReason) {
                StaySilentWithReasonTool
            } else {
                StaySilentTool
            },
        )
    }
}
