package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.config.RuntimeConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.tools.exportHistoryTool
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.sql.DriverManager
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir

class SessionExportTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `named descendants export to separate sibling folders even with long unicode ids`() = runBlocking {
        val root = dir.resolve("sessions")
        val workspace = WorkspaceRuntime(RuntimeConfig(sessions = root.toString()))
        val llm = scriptedLlm { _, _ -> error("unexpected inference") }
        AgentRegistry(openDatabase(dir.resolve("db").toString()), mapOf("fake" to llm)).use { registry ->
            val ids = listOf("chat:a", "chat:a/reader", "chat:a%2Freader", "chat:a/reader/" + "史官".repeat(50))
            val folders = ids.map { id ->
                val agent = registry.getOrCreate(id) { AgentSpec("fake", "chat") }
                agent.session.append(ModelItem.of(inputMessage("user", id)))
                val result = exportHistoryTool(agent, workspace).execute(buildJsonObject {})
                assertFalse(result.isError, result.toString())
                val body = (result.content.single() as LlmInputContent.Text).text
                val path = Path.of(Json.parseToJsonElement(body).jsonObject.getValue("path").jsonPrimitive.content)
                assertEquals(root, path.parent)
                assertEquals(1, path.toFile().listFiles()!!.size)
                path
            }
            assertEquals(ids.size, folders.toSet().size)
        }
    }

    @Test
    fun `export repairs modified shards across restarts without exposing other histories or following links`() = runBlocking {
        val path = dir.resolve("db").toString()
        val id = "chat:telegram:-1"
        val root = dir.resolve("cat's sessions")
        val workspace = WorkspaceRuntime(RuntimeConfig(sessions = root.toString(), scratchpad = dir.resolve("scratch").toString()))
        val llm = scriptedLlm { _, _ -> error("unexpected inference") }
        fun registry() = AgentRegistry(openDatabase(path), mapOf("fake" to llm))
        fun AgentRegistry.owner() = getOrCreate(id) {
            AgentSpec("fake", "chat", tools = { listOf(exportHistoryTool(it, workspace)) })
        }
        suspend fun Agent.export() {
            val result = tools.single { it.name == "export_history" }.execute(buildJsonObject {})
            assertFalse(result.isError, result.toString())
        }
        val folder = root.resolve(id)
        val first = folder.resolve("0000000000000000.jsonl")
        val second = folder.resolve("0000000000010000.jsonl")
        val stamp = FileTime.fromMillis(1000000)
        registry().use { registry ->
            val agent = registry.owner()
            registry.getOrCreate("other") { AgentSpec("fake", "other") }
                .session.append(ModelItem.of(inputMessage("user", "not-my-history")))
            val entry = agent.session.append(ApplicationItem("chat_item", """{
                "type":"message",
                "text":"一\n二"
            }"""))
            agent.session.compact(entry.id, listOf(ModelItem.of(inputMessage("user", "summary"))))
            DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
                db.createStatement().use { it.execute("UPDATE sqlite_sequence SET seq=9999 WHERE name='session_entries'") }
            }
            agent.session.appendOutput("fake", listOf(Json.parseToJsonElement("""{"type":"reasoning","text":"secret"}""").jsonObject))
            agent.export()
            assertFalse(second.exists())
            assertEquals(listOf("chat_item", "compacted"), first.readLines().map {
                Json.parseToJsonElement(it).jsonObject.getValue("type").jsonPrimitive.content
            })
            Files.setLastModifiedTime(first, stamp)
            agent.session.append(ModelItem.of(inputMessage("user", "new")))
            agent.export()
            assertEquals(stamp, Files.getLastModifiedTime(first))
            assertEquals("10001", Json.parseToJsonElement(second.readLines().single()).jsonObject.getValue("id").jsonPrimitive.content)
        }
        val saved = first.readText() to second.readText()
        first.writeText("x".repeat(first.toFile().length().toInt()))
        val target = dir.resolve("untouched").apply { writeText("safe") }
        Files.delete(second)
        Files.createSymbolicLink(second, target)
        val fake = folder.resolve("0000000000050000.jsonl").apply { writeText("fake") }
        registry().use { it.owner().export() }
        assertEquals(saved, first.readText() to second.readText())
        assertFalse(fake.exists())
        assertFalse(Files.isSymbolicLink(second))
        assertEquals("safe", target.readText())
        assertFalse(dir.resolve("scratch").exists())
    }
}
