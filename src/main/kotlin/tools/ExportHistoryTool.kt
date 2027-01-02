package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

internal fun exportHistoryTool(agent: Agent, workspace: WorkspaceRuntime): AgentTool = workTool<JsonObject>(
    name = "export_history",
    description = "Export your session history, including entries before compaction, as JSON Lines. " +
        "Returns the workspace directory, the number of files and the last processed session ID.",
    parameters = {},
    lane = ToolExecutionLane.SERIAL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    backgroundable = true,
    execute = {
        val session = agent.session as SqliteSession
        session.exports.mutex.withLock { exportHistory(session, workspace) }
    },
)

private val script by lazy {
    val bytes = checkNotNull(WorkspaceRuntime::class.java.getResourceAsStream("/runtime/session_export.py"))
        .use { it.readBytes() }
    Base64.getEncoder().encodeToString(bytes)
}

private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

// 每个会话独占一层目录，递归搜索持有者的导出时不会读到子代理的分片。
private fun exportFolder(id: String): String {
    require(id.isNotBlank() && id != "." && id != ".." && '\u0000' !in id)
    val folder = id.replace("%", "%25").replace("/", "%2F")
    if (folder.toByteArray().size <= 255) return folder
    return "%H" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).toHexString()
}

private suspend fun exportHistory(session: SqliteSession, workspace: WorkspaceRuntime): ToolOutcome {
    val root = workspace.config.sessions.trimEnd('/').ifEmpty { "/" }
    val agent = exportFolder(session.agentId)
    val path = root.trimEnd('/') + "/" + agent
    suspend fun command(action: String, args: JsonObjectBuilder.() -> Unit = {}): String {
        val json = buildJsonObject {
            put("action", action)
            put("root", root)
            put("agent", agent)
            args()
        }
        val input = Base64.getEncoder().encodeToString(json.toString().toByteArray())
        val result = workspace.exec("""python3 -ISB -c "import base64;exec(base64.b64decode('$script'))" $input""", 5.minutes)
        check(!result.timedOut) { "Timed out during $action of $path" }
        check(!result.outputCapped) { "Session export $action output exceeded the workspace limit" }
        check(result.exitCode == 0) { "Session export $action failed (${result.exitCode}): ${result.output.trim()}" }
        return result.output.trim()
    }

    val exports = session.exports
    val plan = exports.plan()
    val files = Json.decodeFromString<Map<String, String?>>(command("inspect")).toMutableMap()
    val shardName = Regex("""[0-9]+\.jsonl""")
    check(files.keys.all(shardName::matches)) { "Invalid session shard name in $path" }
    var count = 0
    for (shard in plan) {
        val name = shard.fileName
        val present = files.containsKey(name)
        val found = files.remove(name)
        if (shard.checksum == EMPTY_SHA256 && !present) continue
        if (shard.checksum != null && found == shard.checksum && found != EMPTY_SHA256) {
            count++
            continue
        }
        val temp = ".export-${UUID.randomUUID()}.tmp"
        lateinit var hash: String
        workspace.writeFile("$path/$temp", 5.minutes) { hash = exports.write(shard, it) }
        command("publish") {
            put("temp", temp)
            put("file", name)
            put("checksum", hash)
            put("empty", hash == EMPTY_SHA256)
        }
        exports.published(shard, hash)
        if (hash != EMPTY_SHA256) count++
    }
    for (extra in files.keys.chunked(200)) {
        command("remove") { put("files", Json.encodeToJsonElement(extra)) }
    }
    return ToolOutcome.json(buildJsonObject {
        put("path", path)
        put("files", count)
        put("through", plan.lastOrNull()?.through ?: 0L)
    })
}
