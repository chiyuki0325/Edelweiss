package ink.chyk.edelweiss.agent.session

import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir

class SessionTest {
    @TempDir
    lateinit var directory: Path
    private val file get() = directory.resolve("history.db").toString()

    private fun message(text: String) =
        ModelItem.of(ResponseItem.Message("user", listOf(ContentItem.InputText(text))))

    private fun parse(raw: String) = ModelItem.fromJson(LlmJson.parseToJsonElement(raw).jsonObject)

    private fun SessionContext.wireInput() = LlmJson.parseToJsonElement(input().toString())

    @Test
    fun `application payloads cannot impersonate tool calls and need a renderer only at request time`() = runBlocking {
        val payload = """{"type":"function_call","call_id":"a"}"""
        val db = openDatabase(file)
        for (session in listOf(InMemorySession("snow"), SqliteSession("snow", db))) {
            session.append(ApplicationItem("example", payload))
            val restored = if (session is SqliteSession) SqliteSession("snow", openDatabase(file)) else session
            assertEquals(payload, (restored.history().single().entry as ApplicationItem).raw)
            val context = restored.context("test")
            assertTrue(context.unfinishedCalls().isEmpty())
            assertFailsWith<IllegalStateException> { context.input() }
            restored.compact(1, listOf(message("summary")))
            assertEquals(1, restored.context("test").input().size)
        }
    }

    @Test
    fun `restart preserves calls without results and unmodeled response fields`() = runBlocking {
        val first = SqliteSession("a", openDatabase(file))
        val message = parse("""{"type":"message","role":"assistant","phase":null,"content":[{"type":"output_text","text":"OK","new":[1,null]}]}""")
        val future = parse("""{"type":"future_item","data":{"nested":true}}""")
        val call = ResponseItem.FunctionCall("call_1", "search", """{ "q": "hello" }""")
        val output = listOf(message, future, ModelItem.of(call))
        val batch = first.append(output)

        val db = openDatabase(file)
        val restored = SqliteSession("a", db)
        val other = SqliteSession(agentId = "b", database = db)
        val foreign = other.append(message("other agent"))
        assertTrue(foreign.id > batch.last().id)
        other.compact(foreign.id, listOf(message("other summary")))
        assertEquals(2, other.history().size)
        val items = restored.history().map { it.entry as ModelItem }
        assertEquals("assistant", (items.first().decode() as ResponseItem.Message).role)
        assertEquals(call, items.last().decode())
        assertEquals(output.map { it.raw }, items.map { it.raw })
        assertEquals(JsonArray(output.map { LlmJson.parseToJsonElement(it.raw) }), restored.context("test").wireInput())

        val result = ResponseItem.FunctionCallOutput("call_1", """ok"}, {"type":"message"}""")
        val saved = restored.append(ModelItem.of(result))
        assertTrue(saved.id > foreign.id)
        val newest = restored.latest(before = null, limit = 2)
        assertEquals(listOf(saved.id, batch.last().id), newest.map { it.id })
        assertEquals(batch.take(2).map { it.id }.reversed(), restored.latest(newest.last().id, 2).map { it.id })
        assertFailsWith<IllegalArgumentException> { restored.compact(foreign.id, listOf(message("wrong agent"))) }
        val history = first.history(after = batch[1].id)
        assertEquals(listOf(batch.last().id, saved.id), history.map { it.id })
        assertEquals(result, (history.last().entry as ModelItem).decode())
        assertEquals(4, (first.context("test").wireInput() as JsonArray).size)
    }

    @Test
    fun `switching models filters only foreign reasoning without rewriting history`() = runBlocking {
        val message = message("observation")
        val reasoning = parse("""{"type":"reasoning","encrypted_content":"opaque","summary":[]}""")
        val reply = parse("""{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hello"}]}""")
        val call = ModelItem.of(ResponseItem.FunctionCall("a", "tool", "{}"))
        val result = ModelItem.of(ResponseItem.FunctionCallOutput("a", "ok"))
        for (session in listOf(InMemorySession("snow"), SqliteSession("snow", openDatabase(file)))) {
            session.append(message)
            session.appendOutput("first", listOf(reasoning, reply, call).map { LlmJson.parseToJsonElement(it.raw).jsonObject })
            session.append(result)
            session.appendOutput("second", listOf(LlmJson.parseToJsonElement(reasoning.raw).jsonObject))
            val restored = if (session is SqliteSession) SqliteSession("snow", openDatabase(file)) else session
            assertEquals(listOf(1L, 3L, 4L, 5L, 6L), restored.context("second").tail.map { it.id })
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), restored.context("first").tail.map { it.id })
            assertEquals(
                listOf(null, "first", "first", "first", null, "second"),
                restored.history().map { (it.entry as ModelItem).sourceModel },
            )
        }
    }

    @Test
    fun `a cutoff cannot strand a parallel call or hide one awaiting recovery`() = runBlocking {
        val session = SqliteSession("a", openDatabase(file))
        val summary = message("summary")
        session.append(listOf("a", "b").map { ModelItem.of(ResponseItem.FunctionCall(it, "test", "{}")) })
        session.append(ModelItem.of(ResponseItem.FunctionCallOutput("b", "ok")))
        assertFailsWith<IllegalArgumentException> { session.compact(3, listOf(summary)) }
        session.append(ModelItem.of(ResponseItem.FunctionCallOutput("a", "ok")))
        assertFailsWith<IllegalArgumentException> { session.compact(3, listOf(summary)) }
        session.compact(4, listOf(summary))
        assertTrue(session.context("test").tail.isEmpty())
    }

    @Test
    fun `compaction keeps the original tail and replaces the prior summary`() = runBlocking {
        for (session in listOf(InMemorySession("a"), SqliteSession("a", openDatabase(file)))) {
            val batch = session.append(listOf(message("a"), message("b"), message("c")))
            session.compact(batch.first().id, listOf(message("summary 1")))
            session.append(message("d"))
            session.compact(batch[1].id, listOf(message("meta"), message("summary 2")))
            val restored = if (session is SqliteSession) SqliteSession("a", openDatabase(file)) else session
            val context = restored.context("test")
            assertEquals(listOf(3L, 5L), context.tail.map { it.id })
            val expected = listOf("meta", "summary 2", "c", "d").map { LlmJson.parseToJsonElement(message(it).raw) }
            assertEquals(JsonArray(expected), context.wireInput())
            assertEquals(3, restored.history(through = 3).size)
            assertEquals(2, restored.history().count { it.entry is Compaction })
            for (invalid in listOf(1L, 2L, 4L, 7L)) {
                assertFailsWith<IllegalArgumentException> { restored.compact(invalid, listOf(message("invalid"))) }
            }
            assertEquals(6, restored.history().size)
        }
    }
}
