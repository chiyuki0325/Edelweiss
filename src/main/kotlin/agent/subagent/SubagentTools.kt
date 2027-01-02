package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val SPAWN_AGENT_TOOL_NAME = "spawn_agent"
const val MESSAGE_AGENT_TOOL_NAME = "message_agent"

@Serializable
private data class SpawnAgentArgs(
    val task: String,
    val id: String? = null,
    val context: String? = null,
    @SerialName("expected_output")
    val expectedOutput: String? = null,
)

@Serializable
private data class MessageAgentArgs(
    val to: String,
    val message: String,
    @SerialName("still_working")
    val stillWorking: Boolean = false,
)

/** 创建子代理的工具；只装配给持有者。 */
fun spawnAgentTool(manager: SubagentManager): AgentTool = typedTool(
    serializer = SpawnAgentArgs.serializer(),
    name = SPAWN_AGENT_TOOL_NAME,
    description = "Create a subagent to complete a task. Returns the new agent's id.",
    parameters = objectSchema {
        string(
            name = "id",
            description = "Local id unique among your subagents. Letters, digits, hyphens and underscores only. " +
                "The names parent and sa-<digits> are reserved. Omit for an automatic id.",
            minLength = 1,
        )
        string(
            name = "task",
            description = "The task for the subagent to complete.",
            required = true,
            minLength = 1,
        )
        string(
            name = "context",
            description = "Additional context for the task.",
        )
        string(
            name = "expected_output",
            description = "The expected output of the task.",
        )
    },
    validate = { args ->
        buildList {
            args.id?.let(::localIdError)?.let { add(it) }
            if (args.task.isBlank()) add("task must not be blank")
        }
    },
    execute = { args, metadata ->
        try {
            val childId = manager.spawn(args.task, args.context, args.expectedOutput, metadata, id = args.id)
            ToolOutcome.json(
                element = buildJsonObject { put("agent_id", childId) },
                stillWorking = true,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ToolOutcome.error(error.message ?: error::class.simpleName ?: "spawn_agent failed")
        }
    },
)

/** 给父代理或自己的某个子代理发消息的工具；持有者与子代理都有。 */
fun messageAgentTool(agent: Agent): AgentTool = typedTool<MessageAgentArgs>(
    name = MESSAGE_AGENT_TOOL_NAME,
    description = "Send a message to the parent agent or a subagent. Returns { ok: true } after the message is stored.",
    parameters = objectSchema {
        string(
            name = "to",
            description = "`parent`, or the local id of one of your direct subagents.",
            required = true,
            minLength = 1,
        )
        string(
            name = "message",
            description = "The message text.",
            required = true,
        )
        boolean(
            name = "still_working",
            description = "Whether this run continues with more tool calls after the message. Defaults to false.",
        )
    },
    execute = { args ->
        try {
            deliverAgentMessage(agent, args.to, args.message)
            ToolOutcome.json(
                element = buildJsonObject { put("ok", true) },
                stillWorking = args.stillWorking,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ToolOutcome.error(error.message ?: error::class.simpleName ?: "message_agent failed")
        }
    },
)

private suspend fun deliverAgentMessage(agent: Agent, to: String, message: String) {
    if (to == "parent") {
        val parentMailbox = agent.parentMailbox
            ?: error("Agent ${agent.id} has no parent agent")
        parentMailbox.post(agent.id, AgentMessageType.MESSAGE, message)
        return
    }
    val manager = agent.subagents
        ?: error("Agent ${agent.id} has no subagents")
    manager.sendMessage(to, message)
}
