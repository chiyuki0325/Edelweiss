package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.chat.ChatSession

/** 按单个聊天会话的配置与适配器能力，装配该会话可用的工具列表。 */
class ChatToolFactory {
    fun createTools(session: ChatSession): List<AgentTool> = buildList {
        val toolsConfig = session.chatConfig.tools
        add(
            if (toolsConfig.staySilent.recordReason) {
                StaySilentWithReasonTool
            } else {
                StaySilentTool
            },
        )
    }
}
