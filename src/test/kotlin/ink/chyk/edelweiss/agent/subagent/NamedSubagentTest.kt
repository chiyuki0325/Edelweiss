package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.tool.ToolPreparation
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

class NamedSubagentTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `simultaneous spawns reserve the name once per parent without consuming a second task`() = runBlocking {
        val db = openDatabase(dir.resolve("mail.db").toString())
        for (store in listOf(InMemoryAgentMailboxStore(), AgentMessageRepository(db))) {
            val attempts = List(2) {
                async { runCatching { store.insertTask("a", "work", localId = "史官") } }
            }.awaitAll()
            assertEquals(1, attempts.count { it.isSuccess })
            assertContains(attempts.single { it.isFailure }.exceptionOrNull()!!.message!!, "already exists")
            assertEquals(1, store.load("a/史官", 0).size)
            assertEquals("b/史官", store.insertTask("b", "work", localId = "史官").to)
            val auto = store.insertTask("a", "another")
            assertEquals("sa-${auto.id}", auto.to)
            assertEquals("${auto.to}/史官", store.insertTask(auto.to, "nested", localId = "史官").to)
        }
    }

    @Test
    fun `tools and letters use local names across nesting and restart while sessions stay separate`() = runBlocking {
        val path = dir.resolve("agents.db").toString()
        val ends = ConcurrentHashMap<String, Channel<Unit>>()
        fun ended(id: String) = ends.computeIfAbsent(id) { Channel(Channel.UNLIMITED) }
        suspend fun awaitEnd(id: String) = withTimeout(5000) { ended(id).receive() }
        val llm = scriptedLlm { _, _ -> listOf(inputMessage("assistant", "done").toJson()) }
        fun registry(): AgentRegistry {
            val db = openDatabase(path)
            return AgentRegistry(db, mapOf("fake" to llm), mailboxStore = AgentMessageRepository(db), onCreated = { agent ->
                agent.addEventListener { if (it is AgentEvent.RunEnded) ended(agent.id).trySend(Unit) }
            })
        }
        fun AgentRegistry.owner() = getOrCreate("chat:room") {
            AgentSpec("fake", "room", subagents = SubagentSpec(
                systemPrompt = { "" }, tools = { emptyList() }, maxDepth = 2,
                compaction = AgentCompactionSpec(8000, 100),
            ))
        }
        suspend fun Agent.spawn(name: String) {
            val tool = tools.single { it.name == "spawn_agent" }
            fun args(id: String) = buildJsonObject { put("task", "first"); put("id", id) }
            for (bad in listOf("", "parent", "sa-42", "..", "a/b")) {
                assertIs<ToolPreparation.Rejected>(tool.prepare(args(bad)))
            }
            val outcome = tool.execute(args(name))
            assertFalse(outcome.isError, outcome.toString())
            assertEquals("""{"agent_id":"$name"}""", (outcome.content.single() as LlmInputContent.Text).text)
            awaitEnd("$id/$name")
        }
        registry().use { registry ->
            val owner = registry.owner()
            owner.spawn("historian")
            val child = registry.find("chat:room/historian")!!
            assertContains(child.lastRequest!!.call.input.toString(), """from=\"parent\"""")
            child.spawn("reader")
            awaitEnd(child.id)
            assertFailsWith<IllegalArgumentException> { owner.subagents!!.sendMessage("historian/reader", "wrong") }
            val result = owner.inbox!!.load(owner.id, 0).first()
            assertEquals(child.id, result.from)
            assertContains(result.render({ "" }), """from="historian"""")
            val nested = child.inbox!!.load(child.id, 0).last()
            assertContains(nested.render({ "" }), """from="reader"""")
        }
        registry().use { registry ->
            val owner = registry.owner()
            assertEquals(setOf("historian"), owner.subagents!!.childIds())
            assertFailsWith<IllegalArgumentException> { owner.subagents!!.spawn("again", id = "historian") }
            val tool = owner.tools.single { it.name == "message_agent" }
            val outcome = tool.execute(buildJsonObject { put("to", "historian"); put("message", "second") })
            assertFalse(outcome.isError, outcome.toString())
            awaitEnd("chat:room/historian")
            val history = registry.find("chat:room/historian")!!.lastRequest!!.call.input.toString()
            assertContains(history, "first")
            assertContains(history, "second")
            assertTrue("chat:room/historian" !in history)
        }
    }
}
