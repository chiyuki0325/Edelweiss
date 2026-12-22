package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.config.RuntimeConfig
import ink.chyk.edelweiss.runtime.WorkspaceCatalog
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir

class SandboxQueriesTest {
    @Test
    fun `shared shells expose one sandbox while preserving per-chat scratchpads`() {
        val catalog = WorkspaceCatalog(mapOf(
            "a" to RuntimeConfig(),
            "b" to RuntimeConfig(scratchpad = "/tmp/b"),
            "c" to RuntimeConfig(shell = listOf("sudo", "/usr/bin/docker", "exec", "demo", "bash", "-c")),
            "d" to RuntimeConfig(shell = listOf("lxc-attach", "-n", "100", "--", "bash", "-c")),
            "e" to RuntimeConfig(shell = listOf("/usr/bin/ssh", "remote")),
        ))
        assertEquals(listOf("local", "docker", "lxc", "ssh"), catalog.sandboxes.map { it.type })
        assertEquals(listOf("a", "b"), catalog.sandboxes.first().chats)
        assertEquals("/tmp/b", catalog.forChat("b").config.scratchpad)
    }

    @Test
    fun `paths are literal and traversal links and nonregular files are rejected`(@TempDir dir: Path): Unit = runBlocking {
        val queries = SandboxQueries(WorkspaceCatalog(mapOf("chat" to RuntimeConfig())))
        val folder = Files.createDirectory(dir.resolve("a folder"))
        val file = Files.writeString(folder.resolve("示例 '%s' $() ;.txt"), "你好")
        Files.createSymbolicLink(dir.resolve("shortcut"), folder)
        val result = queries.files("1", dir.toString(), "示例", false)!!
        assertEquals(file.toString(), result["entries"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("你好", queries.files("1", file.toString(), "", true)!!["data"]!!.jsonPrimitive.content)
        for (bad in listOf(dir.resolve(".."), dir.resolve("shortcut").resolve(file.fileName), dir)) {
            assertTrue("error" in queries.files("1", bad.toString(), "", true)!!)
        }
    }
}
