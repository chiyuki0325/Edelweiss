package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.ToolExecutionLane
import ink.chyk.edelweiss.agent.ToolOutcome
import ink.chyk.edelweiss.agent.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.agentTool
import ink.chyk.edelweiss.chat.ChatSession
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val ENTER_FOCUS_TOOL_NAME = "enter_focus"

private val ENTER_FOCUS_OK = buildJsonObject { put("ok", true) }

/**
 * 让当前聊天运行进入 focus 模式，在回到 IDLE 前屏蔽新消息触发的推理期打断，
 * 同时放宽同一次运行内 `send_message` 的字数与口癖拦截。
 *
 * 位于 [ToolExecutionLane.PRELUDE]，保证同一 step 里排在后面的 `send_message` 能立刻看到 focus 状态。
 */
fun enterFocusTool(session: ChatSession): AgentTool = agentTool(
    name = ENTER_FOCUS_TOOL_NAME,
    description =
        "Enter focus mode so your current task is not interrupted by new messages. " +
            "Use this when you need to complete multi-step work (fetch a link, research a topic, run commands) " +
            "without being disturbed.",
    lane = ToolExecutionLane.PRELUDE,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    execute = { _, _ ->
        session.scheduler?.enterFocus()
        ToolOutcome.json(ENTER_FOCUS_OK, stillWorking = true)
    },
)
