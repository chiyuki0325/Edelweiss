package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.agentTool
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val STAY_SILENT_TOOL_NAME = "stay_silent"

const val STAY_SILENT_REASON_ARGUMENT = "reason"

private const val STAY_SILENT_DESCRIPTION =
    "Mark this evaluation as a deliberate choice to stay silent. " +
        "Use only when you have considered the chat and decided not to speak. "

private val STAY_SILENT_OK = buildJsonObject { put("ok", true) }

@Serializable
private data class StaySilentReasonArgs(
    @SerialName(STAY_SILENT_REASON_ARGUMENT) val reason: String? = null,
)

/** 让模型显式表达「已读但决定不发言」的终结工具（无参数版本，适用于思维链可见的模型）。 */
object StaySilentTool : AgentTool by agentTool(
    name = STAY_SILENT_TOOL_NAME,
    description = STAY_SILENT_DESCRIPTION,
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    execute = { ToolOutcome.json(STAY_SILENT_OK, stillWorking = false) },
)

/**
 * 带可选 `reason` 字段的 `stay_silent` 工具，用于加密思维链模型，
 * 便于在工具调用记录里观察模型保持沉默的原因。
 */
object StaySilentWithReasonTool : AgentTool by typedTool<StaySilentReasonArgs>(
    name = STAY_SILENT_TOOL_NAME,
    description = STAY_SILENT_DESCRIPTION,
    parameters = objectSchema {
        string(
            name = STAY_SILENT_REASON_ARGUMENT,
            description = "Brief internal note on why you are staying silent (not shown to anyone).",
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    execute = { ToolOutcome.json(STAY_SILENT_OK, stillWorking = false) },
)
