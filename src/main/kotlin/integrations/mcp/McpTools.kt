package ink.chyk.edelweiss.integrations.mcp

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.agentTool
import ink.chyk.edelweiss.config.McpServerConfig
import ink.chyk.edelweiss.config.McpToolExposure
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * 按 chat 引用的 MCP server 条目及其工具映射，装配暴露给该 chat agent 的工具。
 *
 * 某个 server 连不上时它的工具缺席；映射规则见 [McpServerConfig.toolMapping]。
 * 只要有一个 server 声明了 resources 能力，就附带 `list_mcp_resources` 与 `read_mcp_resource`。
 */
fun mcpTools(
    serverNames: List<String>,
    manager: McpClientManager,
    workspaceRuntime: WorkspaceRuntime,
): List<AgentTool> = buildList {
    val folded = mutableListOf<McpToolBinding>()
    val resourceServers = mutableListOf<McpServer>()
    for (serverName in serverNames) {
        val server = manager.server(serverName) ?: continue
        val mapping = server.toolMapping
        for (remote in server.connection.tools) {
            val exposure = if (mapping.isEmpty()) McpToolExposure.Original else mapping[remote.name] ?: continue
            val exposedName = when (exposure) {
                McpToolExposure.Hidden -> continue
                McpToolExposure.Original -> remote.name
                is McpToolExposure.Renamed -> exposure.name
            }
            val binding = McpToolBinding(server, exposedName, remote)
            if (server.folded) folded += binding else add(binding.asAgentTool(workspaceRuntime))
        }
        if (server.connection.supportsResources) {
            resourceServers += server
        }
    }
    if (folded.isNotEmpty()) {
        addAll(foldedMcpTools(folded, workspaceRuntime))
    }
    if (resourceServers.isNotEmpty()) {
        add(listMcpResourcesTool(resourceServers))
        add(readMcpResourceTool(resourceServers, workspaceRuntime))
    }
}

/** [name] 是当前 chat 可见的工具名，向 server 发请求时使用 [remote] 的原名。 */
internal data class McpToolBinding(
    val server: McpServer,
    val name: String,
    val remote: Tool,
)

private fun McpToolBinding.asAgentTool(workspaceRuntime: WorkspaceRuntime): AgentTool = agentTool(
    name = name,
    description = remote.description,
    parameters = remote.inputSchema.toJsonObject(),
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    validate = { arguments ->
        if (arguments is JsonObject) emptyList() else listOf("Tool arguments must be a JSON object.")
    },
) { arguments ->
    val params = arguments as? JsonObject
        ?: return@agentTool ToolOutcome.error("Tool arguments must be a JSON object.")
    call(params, workspaceRuntime)
}

internal suspend fun McpToolBinding.call(
    params: JsonObject,
    workspaceRuntime: WorkspaceRuntime,
): ToolOutcome {
    return try {
        val result = server.connection.client.callTool(
            CallToolRequest(CallToolRequestParams(name = remote.name, arguments = params)),
            server.requestOptions,
        )
        mcpToolOutcome(result, workspaceRuntime)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        ToolOutcome.error("MCP server '${server.name}' tool '${remote.name}' failed: ${error.describe()}")
    }
}

/** 远端工具的入参 schema 原样交给模型；没有 `properties` 时补一个空的，与内置工具的 schema 形状一致。 */
internal fun ToolSchema.toJsonObject(): JsonObject {
    val encoded = McpJson.encodeToJsonElement(ToolSchema.serializer(), this) as JsonObject
    return if ("properties" in encoded) encoded else JsonObject(encoded + ("properties" to JsonObject(emptyMap())))
}
