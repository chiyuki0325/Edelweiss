package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.adapter.ReactionAdapter
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentTool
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

/**
 * 按单个聊天会话的配置与适配器能力，装配该会话 agent 可用的工具列表。
 *
 * 由 [AgentSpec.tools] 在 agent 的壳建好之后调用，工具因此拿得到 [agent]：
 * `enter_focus` 和 `send_message` 的各个 guard 读写的是 [Agent.tempStates] 里本次运行的状态。
 */
fun chatTools(
    agent: Agent,
    session: ChatSession,
    workspaceRuntime: WorkspaceRuntime,
    outputLimiter: ToolOutputLimiter,
    systemOneClient: SystemOneClient? = null,
): List<AgentTool> = buildList {
    val toolsConfig = session.chatConfig.tools

    add(sendMessageTool(agent, session, workspaceRuntime, buildSendMessageHooks(session, systemOneClient)))

    if (session.adapter is ReactionAdapter) {
        add(reactMessageTool(session, toolsConfig.reactMessage.disabledReactions))
    }

    add(enterFocusTool(agent))

    add(
        if (toolsConfig.staySilent.recordReason) {
            StaySilentWithReasonTool
        } else {
            StaySilentTool
        },
    )

    add(SleepTool)

    add(bashTool(workspaceRuntime, outputLimiter, toolsConfig.maxOutputBytes))
}

private fun buildSendMessageHooks(
    session: ChatSession,
    systemOneClient: SystemOneClient?,
): List<SendMessageHook> = buildList {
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
