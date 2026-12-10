package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.adapter.ReactionAdapter
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.BackgroundTaskManager
import ink.chyk.edelweiss.agent.ToolOutputLimiter
import ink.chyk.edelweiss.chat.ChatSession
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.tools.sendmessage.ConcessionGuard
import ink.chyk.edelweiss.tools.sendmessage.DefensiveWritingGuard
import ink.chyk.edelweiss.tools.sendmessage.MessageLengthGuard
import ink.chyk.edelweiss.tools.sendmessage.QueshiGuard
import ink.chyk.edelweiss.tools.sendmessage.RigidContrastGuard
import ink.chyk.edelweiss.tools.sendmessage.SendMessageHook
import ink.chyk.edelweiss.tools.sendmessage.sendMessageTool

/** 按单个聊天会话的配置与适配器能力，装配该会话可用的工具列表。 */
class ChatToolFactory(
    private val workspaceRuntime: WorkspaceRuntime,
    private val outputLimiter: ToolOutputLimiter,
    private val systemOneClient: SystemOneClient? = null,
    private val backgroundTasks: BackgroundTaskManager? = null,
) {
    fun createTools(session: ChatSession): List<AgentTool> = buildList {
        val toolsConfig = session.chatConfig.tools

        val sendHooks = buildSendMessageHooks(session)
        sendHooks.forEach { hook -> session.onRunSettled(hook::onRunSettled) }
        add(sendMessageTool(session, workspaceRuntime, sendHooks))

        if (session.adapter is ReactionAdapter) {
            add(reactMessageTool(session, toolsConfig.reactMessage.disabledReactions))
        }

        add(enterFocusTool(session))

        add(
            if (toolsConfig.staySilent.recordReason) {
                StaySilentWithReasonTool
            } else {
                StaySilentTool
            },
        )

        add(bashTool(workspaceRuntime, outputLimiter))
        if (backgroundTasks != null) {
            add(killTaskTool(backgroundTasks))
        }
    }

    private fun buildSendMessageHooks(session: ChatSession): List<SendMessageHook> = buildList {
        val sendCfg = session.chatConfig.tools.sendMessage
        val humanCfg = session.chatConfig.humanLikeness
        sendCfg.maxBytes?.let { add(MessageLengthGuard(it)) }
        if (humanCfg.rejectQueshi) add(QueshiGuard())
        if (humanCfg.rejectConcession) add(ConcessionGuard())
        if (humanCfg.rejectRigidContrast) add(RigidContrastGuard())
        if (humanCfg.rejectDefensiveWriting && systemOneClient != null) {
            add(DefensiveWritingGuard(systemOneClient))
        }
        add(session.humanLikenessTracker)
    }
}
