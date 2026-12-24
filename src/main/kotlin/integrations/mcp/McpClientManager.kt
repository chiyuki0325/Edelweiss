package ink.chyk.edelweiss.integrations.mcp

import ink.chyk.edelweiss.config.McpServerConfig
import ink.chyk.edelweiss.config.McpToolExposure
import ink.chyk.edelweiss.config.McpTransportType
import ink.chyk.edelweiss.runtime.destroyProcessTree
import ink.chyk.edelweiss.util.outboundHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory

/** 构造 MCP 传输用的 Ktor [HttpClient]，由调用方负责关闭。 */
fun mcpHttpClient(proxy: Proxy? = null): HttpClient = outboundHttpClient(proxy) {
    // 传输自己按状态码决定后续动作（404 重开 session、405 关掉事件流），非 2xx 不能在这里直接抛
    expectSuccess = false
    install(SSE)
}

/**
 * 一条连上的 MCP server 连接。
 *
 * [tools] 是握手后一次拉全的工具清单，启动后不再刷新；
 * [process] 只在 stdio 传输下存在，由 [close] 回收。
 */
class McpConnection internal constructor(
    val client: Client,
    private val process: Process?,
    val tools: List<Tool>,
    val supportsResources: Boolean,
) : AutoCloseable {
    override fun close() {
        runBlocking { client.close() }
        process?.let(::terminate)
    }
}

/**
 * 某个配置条目连上后的样子：条目名、它用的连接，以及这个条目自己的工具映射与请求选项。
 *
 * 连接参数相同的条目共用 [connection]，[toolMapping] 与 [requestOptions] 仍按条目各算各的。
 */
class McpServer internal constructor(
    val name: String,
    val connection: McpConnection,
    val toolMapping: Map<String, McpToolExposure>,
    val folded: Boolean,
    val description: String?,
    val requestOptions: RequestOptions?,
)

/**
 * 进程内所有 MCP server 连接的持有者。
 *
 * [connect] 在应用启动时连接 [servers] 里的每个条目：连不上的只记日志，它的工具随之缺席；
 * 连接参数相同的条目共用一条连接。工具映射里写了 server 上并不存在的工具名属于配置错误，直接失败。
 */
class McpClientManager(
    private val servers: Map<String, McpServerConfig>,
    private val httpClient: HttpClient,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 条目名 -> 连上后的条目；连接参数相同的条目指向同一个 [McpConnection]。 */
    private val connected = LinkedHashMap<String, McpServer>()
    private val opened = LinkedHashMap<String, McpConnection>()

    suspend fun connect() {
        for ((name, config) in servers) {
            val connection = opened[config.connectionKey] ?: try {
                open(config).also { opened[config.connectionKey] = it }
            } catch (error: Exception) {
                logger.warn("MCP server '{}' is unavailable: {}", name, error.describe())
                continue
            }
            val known = connection.tools.mapTo(mutableSetOf()) { it.name }
            val unknown = config.toolMapping.keys.filterNot { it in known }
            require(unknown.isEmpty()) {
                "MCP server '$name' maps unknown tool(s): ${unknown.joinToString()}"
            }
            connected[name] = McpServer(
                name = name,
                connection = connection,
                toolMapping = config.toolMapping,
                folded = config.folded,
                description = config.description,
                // 没写 timeoutSec 时用 SDK 默认的 60 秒
                requestOptions = config.timeoutSec?.let { RequestOptions().copy(timeout = it.seconds) },
            )
            logger.info(
                "MCP server '{}' connected with {} tool(s), resources {}",
                name, connection.tools.size, if (connection.supportsResources) "supported" else "unsupported",
            )
        }
    }

    /** 某个条目连上后的样子；连不上时为 null。 */
    fun server(name: String): McpServer? = connected[name]

    override fun close() {
        val closing = opened.values.toSet()
        opened.clear()
        connected.clear()
        for (connection in closing) {
            runCatching { connection.close() }.onFailure {
                logger.warn("Failed to close MCP connection: {}", it.describe())
            }
        }
    }

    private suspend fun open(config: McpServerConfig): McpConnection {
        val process = if (config.type == McpTransportType.STDIO) startProcess(config) else null
        val client = Client(clientInfo = Implementation(name = CLIENT_NAME, version = CLIENT_VERSION))
        try {
            client.connect(config.transport(process))
            val tools = if (client.serverCapabilities?.tools != null) listAllTools(client) else emptyList()
            return McpConnection(
                client = client,
                process = process,
                tools = tools,
                supportsResources = client.serverCapabilities?.resources != null,
            )
        } catch (error: Throwable) {
            runCatching { runBlocking { client.close() } }
            process?.let(::terminate)
            throw error
        }
    }

    private fun startProcess(config: McpServerConfig): Process =
        ProcessBuilder(listOfNotNull(config.command) + config.args)
            .apply { environment().putAll(config.environment) }
            .start()

    @Suppress("DEPRECATION")
    private fun McpServerConfig.transport(process: Process?): Transport = when (type) {
        McpTransportType.STDIO -> {
            val child = requireNotNull(process)
            StdioClientTransport(
                input = child.inputStream.asSource().buffered(),
                output = child.outputStream.asSink().buffered(),
                error = child.errorStream.asSource().buffered(),
            )
        }

        McpTransportType.STREAMABLE_HTTP -> StreamableHttpClientTransport(
            client = httpClient,
            url = requireNotNull(url),
            requestBuilder = {
                if (omitMethodHeaders) {
                    headers.remove("Mcp-Method")
                    headers.remove("Mcp-Name")
                }
                requestHeaders.forEach { (name, value) -> header(name, value) }
            },
        )

        McpTransportType.SSE -> SseClientTransport(
            client = httpClient,
            urlString = requireNotNull(url),
            requestBuilder = { requestHeaders.forEach { (name, value) -> header(name, value) } },
        )
    }
}

/** 握手后把分页的工具清单一次拉全。 */
private suspend fun listAllTools(client: Client): List<Tool> = buildList {
    var cursor: String? = null
    do {
        val page = client.listTools(ListToolsRequest(PaginatedRequestParams(cursor = cursor)))
        addAll(page.tools)
        cursor = page.nextCursor
    } while (cursor != null)
}

/**
 * 回收 stdio 子进程：先关 stdin 等它自己退出，超时就 SIGTERM，再不行连同子进程树强杀。
 */
private fun terminate(process: Process) {
    runCatching { process.outputStream.close() }
    if (process.waitFor(TERMINATE_GRACE_MS, TimeUnit.MILLISECONDS)) return
    runCatching { process.destroy() }
    if (process.waitFor(TERMINATE_GRACE_MS, TimeUnit.MILLISECONDS)) return
    destroyProcessTree(process)
}

private const val TERMINATE_GRACE_MS = 5_000L
private const val CLIENT_NAME = "edelweiss-next"
private const val CLIENT_VERSION = "1.0"

internal fun Throwable.describe(): String = message ?: javaClass.simpleName
