package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.BackgroundTaskManager
import ink.chyk.edelweiss.agent.KillTaskResult
import ink.chyk.edelweiss.agent.ToolExecutionLane
import ink.chyk.edelweiss.agent.ToolOutcome
import ink.chyk.edelweiss.agent.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.objectSchema
import ink.chyk.edelweiss.agent.typedTool
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val KILL_TASK_TOOL_NAME = "kill_task"

@Serializable
private data class KillTaskArgs(
    @SerialName("task_id")
    val taskId: Long,
)

/**
 * 终止当前 agent 归属的运行中后台任务。
 *
 * 通过 [BackgroundTaskManager.killTask] 按 `agentId` 校验归属并取消对应协程，
 * 避免跨聊天会话误杀其他会话的任务。
 */
fun killTaskTool(backgroundTasks: BackgroundTaskManager): AgentTool = typedTool<KillTaskArgs>(
    name = KILL_TASK_TOOL_NAME,
    description = "Kill a running background task by its task ID.",
    parameters = objectSchema {
        integer(
            name = "task_id",
            description = "The background task ID to kill.",
            required = true,
            minimum = 1,
        )
    },
    lane = ToolExecutionLane.SERIAL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    validate = { args ->
        buildList {
            if (args.taskId <= 0L) add("task_id must be positive")
        }
    },
    execute = { args, context ->
        when (val result = backgroundTasks.killTask(context.agentId, args.taskId)) {
            is KillTaskResult.Killed -> ToolOutcome.json(
                element = buildJsonObject {
                    put("ok", true)
                    put("task_id", result.taskId)
                },
                stillWorking = true,
            )

            is KillTaskResult.NotFound -> ToolOutcome.error(
                message = result.message,
                stillWorking = true,
            )
        }
    },
)
