package ink.chyk.edelweiss.integrations.mcp

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val LIST_MCP_RESOURCES_TOOL_NAME = "list_mcp_resources"
const val READ_MCP_RESOURCE_TOOL_NAME = "read_mcp_resource"

@Serializable
private data class ListResourcesArgs(
    val server: String? = null,
)

@Serializable
private data class ReadResourceArgs(
    val server: String,
    val uri: String,
)

/**
 * 列出 chat 里各 MCP server 暴露的资源。
 *
 * [servers] 只包含声明了 resources 能力的条目。
 */
fun listMcpResourcesTool(servers: List<McpServer>): AgentTool = typedTool<ListResourcesArgs>(
    name = LIST_MCP_RESOURCES_TOOL_NAME,
    description = "List the resources exposed by the MCP servers available in this chat. " +
        "Each entry carries the server name and the uri that read_mcp_resource takes.",
    parameters = objectSchema {
        string(
            name = "server",
            description = "Name of the MCP server to list; omit to list every server.",
            enum = servers.map { it.name },
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    validate = { args ->
        if (args.server != null && servers.none { it.name == args.server }) {
            listOf("server must be one of: ${servers.joinToString { it.name }}")
        } else {
            emptyList()
        }
    },
) { args ->
    val targets = if (args.server != null) listOf(servers.byName(args.server)) else servers
    val resources = mutableListOf<JsonObject>()
    val errors = mutableMapOf<String, String>()
    for (server in targets) {
        try {
            resources += listAllResources(server).map { it.toJson(server.name) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            errors[server.name] = error.describe()
        }
    }
    ToolOutcome.json(
        buildJsonObject {
            put("resources", JsonArray(resources))
            if (errors.isNotEmpty()) {
                put("errors", JsonObject(errors.mapValues { (_, message) -> JsonPrimitive(message) }))
            }
        },
    )
}

/** 读取某个 MCP server 上的一份资源，内容渲染规则与工具结果一致。 */
fun readMcpResourceTool(
    servers: List<McpServer>,
    workspaceRuntime: WorkspaceRuntime,
): AgentTool = typedTool<ReadResourceArgs>(
    name = READ_MCP_RESOURCE_TOOL_NAME,
    description = "Read a resource from an MCP server, given the server name and the resource uri " +
        "returned by list_mcp_resources.",
    parameters = objectSchema {
        string(
            name = "server",
            description = "Name of the MCP server that exposes the resource.",
            required = true,
            enum = servers.map { it.name },
        )
        string(
            name = "uri",
            description = "The uri of the resource to read.",
            required = true,
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    validate = { args ->
        buildList {
            if (servers.none { it.name == args.server }) add("server must be one of: ${servers.joinToString { it.name }}")
            if (args.uri.isBlank()) add("uri must not be blank.")
        }
    },
) { args ->
    val server = servers.byName(args.server)
    try {
        val result = server.connection.client.readResource(
            ReadResourceRequest(ReadResourceRequestParams(uri = args.uri)),
            server.requestOptions,
        )
        ToolOutcome.text(renderResourceContents(result.contents, workspaceRuntime))
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        ToolOutcome.error(
            "Reading resource '${args.uri}' from MCP server '${server.name}' failed: ${error.describe()}",
        )
    }
}

private fun List<McpServer>.byName(name: String): McpServer = first { it.name == name }

private suspend fun listAllResources(server: McpServer): List<Resource> = buildList {
    var cursor: String? = null
    do {
        val page = server.connection.client.listResources(
            ListResourcesRequest(PaginatedRequestParams(cursor = cursor)),
            server.requestOptions,
        )
        addAll(page.resources)
        cursor = page.nextCursor
    } while (cursor != null)
}

private fun Resource.toJson(server: String): JsonObject = buildJsonObject {
    put("server", server)
    put("uri", uri)
    put("name", name)
    description?.let { put("description", it) }
    mimeType?.let { put("mimeType", it) }
    size?.let { put("size", it) }
}
