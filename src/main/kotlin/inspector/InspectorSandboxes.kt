package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.config.RuntimeConfig
import ink.chyk.edelweiss.runtime.Sandbox
import ink.chyk.edelweiss.runtime.WorkspaceCatalog
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.lang.management.ManagementFactory
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*

private val script by lazy {
    val bytes = checkNotNull(WorkspaceRuntime::class.java.getResourceAsStream("/runtime/inspect.py")).use { it.readBytes() }
    Base64.getEncoder().encodeToString(bytes)
}

internal class SandboxQueries(private val catalog: WorkspaceCatalog) {
    private val slots = Semaphore(4)
    private val host = WorkspaceRuntime(RuntimeConfig())

    private suspend fun probe(runtime: WorkspaceRuntime, args: JsonObject): JsonObject = slots.withPermit {
        val input = Base64.getEncoder().encodeToString(args.toString().toByteArray())
        val command = """python3 -ISB -c "import base64;exec(base64.b64decode('$script'))" $input"""
        try {
            val result = runtime.exec(command, 8.seconds)
            val error = when {
                result.timedOut -> "读取工作区超时"
                result.outputCapped -> "返回内容过大，请缩小搜索范围"
                result.exitCode != 0 -> result.output.trim().takeLast(500).ifBlank { "工作区进程退出码 ${result.exitCode}" }
                else -> null
            }
            if (error != null) buildJsonObject { put("error", error) }
            else inspectorJson.parseToJsonElement(result.output.trimEnd().substringAfterLast('\n')).jsonObject
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            buildJsonObject { put("error", error.message ?: error.javaClass.simpleName) }
        }
    }

    private suspend fun system(runtime: WorkspaceRuntime) = probe(runtime, buildJsonObject { put("action", "system") })

    private suspend fun describe(sandbox: Sandbox, metrics: Boolean): JsonObject {
        val info = system(sandbox.runtime)
        val detected = info["environment"]?.jsonPrimitive?.contentOrNull
        val type = if (sandbox.type == "custom" && detected != null) detected else sandbox.type
        return buildJsonObject {
            put("id", sandbox.id)
            put("type", type)
            put("hostname", info["hostname"] ?: JsonNull)
            put("chats", json(sandbox.chats))
            put("scratchpads", json(sandbox.chats.map { catalog.forChat(it).config.scratchpad }.distinct()))
            if (metrics) put("system", info)
        }
    }

    suspend fun list(metrics: Boolean): JsonArray = coroutineScope {
        JsonArray(catalog.sandboxes.map { async { describe(it, metrics) } }.awaitAll())
    }

    suspend fun systems(): JsonObject = coroutineScope {
        val sandboxes = async { list(true) }
        val info = system(host)
        val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        buildJsonObject {
            put("host", info)
            putJsonObject("jvm") {
                put("version", System.getProperty("java.runtime.version"))
                put("heapUsed", heap.used)
                put("heapMax", heap.max)
                put("uptime", ManagementFactory.getRuntimeMXBean().uptime / 1000)
            }
            put("sandboxes", sandboxes.await())
        }
    }

    suspend fun files(id: String, path: String, query: String, preview: Boolean): JsonObject? {
        val sandbox = catalog.sandboxes.find { it.id == id } ?: return null
        if (!path.startsWith("/") || ".." in path.split('/') || '\u0000' in path || path.length > 4096 || query.length > 256) {
            return buildJsonObject { put("error", "路径或搜索条件无效") }
        }
        return probe(sandbox.runtime, buildJsonObject {
            put("action", if (preview) "preview" else "files")
            put("path", path)
            put("query", query)
        })
    }
}

internal fun Route.sandboxRoutes(catalog: WorkspaceCatalog) {
    val queries = SandboxQueries(catalog)
    get("/system") {
        if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
        call.reply(queries.systems())
    }
    get("/sandboxes") {
        if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
        call.reply(queries.list(false))
    }
    for (action in listOf("files", "preview")) {
        get("/sandboxes/{id}/$action") {
            if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
            val params = call.request.queryParameters
            call.reply(queries.files(requireNotNull(call.parameters["id"]), params["path"] ?: "/", params["q"].orEmpty(), action == "preview"))
        }
    }
}
