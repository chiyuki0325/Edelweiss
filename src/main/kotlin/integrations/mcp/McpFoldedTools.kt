package ink.chyk.edelweiss.integrations.mcp

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
private data class ListToolsArgs(val server: String? = null)

@Serializable
private data class CallToolArgs(val server: String, val name: String, val arguments: JsonObject)

/** 发现和调用共用当前 chat 映射后的工具清单，条目之间可以有同名工具。 */
internal fun foldedMcpTools(
    bindings: List<McpToolBinding>,
    workspaceRuntime: WorkspaceRuntime,
): List<AgentTool> {
    val servers = bindings.map { it.server }.distinctBy { it.name }
    val names = servers.map { it.name }
    val byName = mutableMapOf<Pair<String, String>, McpToolBinding>()
    for (binding in bindings) {
        val key = binding.server.name to binding.name
        require(byName.put(key, binding) == null) {
            "MCP server '${binding.server.name}' exposes duplicate tool name '${binding.name}'"
        }
    }

    fun unknownServer(server: String) =
        ToolOutcome.error("Unknown MCP server '$server'. Available servers: ${names.joinToString()}.")

    val list = typedTool<ListToolsArgs>(
        name = "list_mcp_tools",
        description = buildString {
            append("List available MCP tools and their input schemas.")
            val described = servers.filterNot { it.description.isNullOrBlank() }
            if (described.isNotEmpty()) {
                append("\n\nServers:")
                for (server in described) append("\n- ${server.name}: ${server.description}")
            }
        },
        parameters = objectSchema {
            string(
                name = "server",
                description = "Name of the MCP server to list. Omit to list all servers.",
                enum = names,
            )
        },
        lane = ToolExecutionLane.PARALLEL,
        recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    ) { args ->
        if (args.server != null && args.server !in names) return@typedTool unknownServer(args.server)
        val tools = bindings.filter { args.server == null || it.server.name == args.server }
        ToolOutcome.json(buildJsonObject {
            put("tools", JsonArray(tools.map { it.toJson() }))
        })
    }

    val call = typedTool<CallToolArgs>(
        name = "call_mcp_tool",
        description = "Call an MCP tool with the given arguments and return its result.",
        parameters = objectSchema {
            string("server", "Name of the MCP server.", required = true, enum = names)
            string("name", "Name of the tool.", required = true)
            obj(
                name = "arguments",
                description = "Arguments matching the tool's input schema.",
                required = true,
                additionalProperties = true,
            )
        },
        lane = ToolExecutionLane.PARALLEL,
        recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    ) { args ->
        if (args.server !in names) return@typedTool unknownServer(args.server)
        val binding = byName[args.server to args.name]
            ?: return@typedTool ToolOutcome.error(
                "MCP server '${args.server}' has no available tool named '${args.name}'.",
            )
        binding.call(args.arguments, workspaceRuntime)
    }
    return listOf(list, call)
}

private fun McpToolBinding.toJson(): JsonObject = buildJsonObject {
    put("server", server.name)
    put("name", name)
    put("description", remote.description)
    put("inputSchema", remote.inputSchema.toJsonObject())
}
