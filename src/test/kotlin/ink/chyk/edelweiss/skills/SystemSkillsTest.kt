package ink.chyk.edelweiss.skills

import ink.chyk.edelweiss.chat.prompt.renderPrimarySystemPrompt
import ink.chyk.edelweiss.chat.prompt.renderSubagentSystemPrompt
import ink.chyk.edelweiss.config.RuntimeConfig
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class SystemSkillsTest {
    @TempDir lateinit var dir: Path

    private fun workspace(): WorkspaceRuntime {
        val prefix = listOf("bash", "-c", """cd -- "$1" && shift && exec "$@"""", "test", dir.toString())
        return WorkspaceRuntime(RuntimeConfig(
            shell = prefix + RuntimeConfig.DEFAULT_SHELL,
            writeFile = prefix + RuntimeConfig.DEFAULT_WRITE_FILE,
        ))
    }

    @Test
    fun `chat and subagent discover bundled skills in an empty workspace even with a custom root`() = runBlocking {
        val custom = Files.createDirectories(dir.resolve("custom"))
        val runtime = workspace()
        val catalog = scanSkills(runtime, listOf(custom.toString()))
        val skill = catalog.skills.single { it.name == "reading-session" }
        assertTrue(Path.of(skill.path).startsWith(dir))
        assertContains(runtime.readFile(skill.path).decodeToString(), "export_history")
        val prompts = PromptRenderer.forChat(dir.resolve("prompts").toString())
        val primary = renderPrimarySystemPrompt(prompts, "test", "test", "telegram", "", listOf("export_history"), "tmp", catalog)
        val child = renderSubagentSystemPrompt(prompts, "tmp", catalog)
        for (text in listOf(primary, child)) {
            assertContains(text, skill.path)
            assertContains(text, skill.description)
        }

        val override = Files.createDirectories(custom.resolve("other")).resolve("SKILL.md")
        Files.writeString(override, "---\nname: reading-session\ndescription: custom\n---\n")
        val updated = scanSkills(runtime, listOf(custom.toString()))
        assertEquals(override.toString(), updated.skills.single { it.name == skill.name }.path)
        assertTrue(Files.exists(Path.of(skill.path)))
    }

    @Test
    fun `an unmanaged destination is preserved and custom skills still load`() = runBlocking {
        val local = Files.createDirectories(dir.resolve(".edelweiss/skills")).resolve("keep")
        Files.writeString(local, "user data")
        val custom = Files.createDirectories(dir.resolve("custom/notes")).resolve("SKILL.md")
        Files.writeString(custom, "---\nname: notes\ndescription: notes\n---\n")
        val catalog = scanSkills(workspace(), listOf("custom"))
        assertEquals(listOf("notes"), catalog.skills.map { it.name })
        assertEquals("user data", Files.readString(local))
    }

    @Test
    fun `shared workspaces reuse the installed version and replace obsolete files on upgrade`() = runBlocking {
        val runtime = workspace()
        val root = dir.resolve(".edelweiss/skills")
        val file = root.resolve("reading-session/SKILL.md")
        val catalogs = List(3) { async { scanSkills(runtime, emptyList()) } }.awaitAll()
        assertTrue(catalogs.all { catalog -> catalog.skills.any { it.path == file.toString() } })
        val oldTime = FileTime.fromMillis(1_000_000)
        Files.setLastModifiedTime(file, oldTime)
        scanSkills(runtime, emptyList())
        assertEquals(oldTime, Files.getLastModifiedTime(file))
        Files.delete(file)
        scanSkills(runtime, emptyList())
        assertTrue(Files.isRegularFile(file))

        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("another/SKILL.md"))
            it.write("---\nname: another\ndescription: new\n---\n".toByteArray())
            it.putNextEntry(ZipEntry("another/resources/example.txt"))
            it.write("example".toByteArray())
        }
        SystemSkills(bytes.toByteArray()).install(runtime)
        assertEquals("example", Files.readString(root.resolve("another/resources/example.txt")))
        assertFalse(Files.exists(file))
    }
}
