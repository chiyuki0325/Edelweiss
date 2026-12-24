package ink.chyk.edelweiss.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** MCP server 的传输方式。 */
enum class McpTransportType {
    /** 客户端拉起子进程，经 stdin / stdout 收发 JSON-RPC。 */
    STDIO,

    /** 单个 HTTP 端点，POST 发消息，响应可能是 JSON 或 SSE 流。 */
    STREAMABLE_HTTP,

    /** 旧版 HTTP+SSE：GET 开事件流收消息，POST 往服务端给的端点发消息。 */
    SSE,
}

/**
 * `tools` 映射里单个远端工具的处置。
 */
sealed interface McpToolExposure {
    /** 不暴露给模型。 */
    data object Hidden : McpToolExposure

    /** 按远端原名暴露。 */
    data object Original : McpToolExposure

    /** 改用 [name] 暴露。 */
    data class Renamed(val name: String) : McpToolExposure
}

/**
 * 一个 MCP server 的连接方式与工具映射。
 *
 * 连接字段按 [type] 平铺：`STDIO` 用 [command] / [args] / [env]，
 * `STREAMABLE_HTTP` 与 `SSE` 用 [url] / [headers]；另一种传输的字段留空即可。
 *
 * [env]、[headers]、[tools] 保留原始 JSON，键名原样使用：
 * [tools] 由 [toolMapping] 解释，写了就是白名单，值是暴露给模型的名字（字符串）、
 * `true`（原名）或 `false`（不暴露）；不写则该 server 的全部工具按原名暴露。
 */
data class McpServerConfig(
    val type: McpTransportType,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: JsonObject = JsonObject(emptyMap()),
    val url: String? = null,
    val headers: JsonObject = JsonObject(emptyMap()),
    /** 单次请求的超时秒数；不写时用 SDK 默认值。 */
    val timeoutSec: Long? = null,
    val tools: JsonObject = JsonObject(emptyMap()),
    /** 折叠后，模型通过 list_mcp_tools 和 call_mcp_tool 发现和调用该条目的工具。 */
    val folded: Boolean = false,
    /** 在 list_mcp_tools 中展示的条目能力简介。 */
    val description: String? = null,
    /** 部分 Streamable HTTP 服务会拒绝 SDK 自动添加的 Mcp-Method 和 Mcp-Name 请求头。 */
    val omitMethodHeaders: Boolean = false,
) {
    init {
        when (type) {
            McpTransportType.STDIO -> require(!command.isNullOrBlank()) {
                "MCP server of type STDIO requires command"
            }

            McpTransportType.STREAMABLE_HTTP, McpTransportType.SSE -> require(
                url?.startsWith("http://") == true || url?.startsWith("https://") == true,
            ) {
                "MCP server of type $type requires an http(s) url"
            }
        }
        require(timeoutSec == null || timeoutSec > 0) { "MCP server timeoutSec必须为正数" }
    }

    /** 追加到子进程环境变量的键值对。 */
    val environment: Map<String, String> = env.stringValues("env")

    /** 每次 HTTP 请求附带的请求头。 */
    val requestHeaders: Map<String, String> = headers.stringValues("headers")

    val toolMapping: Map<String, McpToolExposure> = tools.mapValues { (remoteName, value) ->
        val primitive = value as? JsonPrimitive
        when {
            primitive == null -> error("MCP tool mapping '$remoteName' must be a string or a boolean")
            primitive.booleanOrNull == true -> McpToolExposure.Original
            primitive.booleanOrNull == false -> McpToolExposure.Hidden
            primitive.isString && primitive.content.isNotBlank() -> McpToolExposure.Renamed(primitive.content)
            else -> error("MCP tool mapping '$remoteName' must be a non-blank string or a boolean")
        }
    }

    /**
     * 连接身份：连接参数完全相同的条目共用同一条连接。
     *
     * 工具暴露方式、条目简介和请求超时均由各条目独立配置。
     */
    val connectionKey: String = listOf(
        type.name,
        command.orEmpty(),
        args.joinToString(" "),
        environment.entries.joinToString(" ") { "${it.key}=${it.value}" },
        url.orEmpty(),
        omitMethodHeaders.toString(),
        requestHeaders.entries.joinToString(" ") { "${it.key}=${it.value}" },
    ).joinToString(" ")
}

private fun JsonObject.stringValues(field: String): Map<String, String> = mapValues { (key, value) ->
    val primitive = value as? JsonPrimitive
    require(primitive != null && primitive.isString) { "MCP server $field '$key' must be a string" }
    primitive.content
}
