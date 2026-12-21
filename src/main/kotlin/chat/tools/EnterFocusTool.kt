package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolContinuation
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.agentTool
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val ENTER_FOCUS_TOOL_NAME = "enter_focus"

/** [Agent.tempStates] 里标记本次运行处于 focus 模式的键；`enter_focus` 写入，调度器和 `send_message` 各 guard 读取。 */
const val FOCUS_MODE = "focus_mode"

private val ENTER_FOCUS_OK = buildJsonObject { put("ok", true) }

/**
 * 让当前聊天运行进入 focus 模式，在回到 IDLE 前屏蔽新消息触发的推理期打断，
 * 同时放宽同一次运行内 `send_message` 的字数与口癖拦截。
 *
 * 状态写在 [Agent.tempStates] 里，`AgentLoop` 下次启动时整个袋子清空，不需要另外的清理。
 * 位于 [ToolExecutionLane.PRELUDE]，先于同 step 的其他泳道执行完毕，确保同 step 内的 `send_message` 能看到 focus 状态。
 */
fun enterFocusTool(agent: Agent): AgentTool = agentTool(
    name = ENTER_FOCUS_TOOL_NAME,
    description =
        "Enter focus mode so your current task is not interrupted by new messages. " +
            "Use this when you need to complete multi-step work (fetch a link, research a topic, run commands) " +
            "without being disturbed.",
    lane = ToolExecutionLane.PRELUDE,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    execute = {
        agent.tempStates[FOCUS_MODE] = true
        ToolOutcome.json(ENTER_FOCUS_OK, continuation = ToolContinuation.DEFER)
    },
)
