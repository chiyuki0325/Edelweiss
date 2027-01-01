package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.SubagentSpec
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class ObservationTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `only heads compete across sources even if the wall clock goes backwards`() {
        fun at(time: Long, vararg texts: String) = Observation(Instant.fromEpochSeconds(time),
            texts.map { ModelItem.of(inputMessage("user", it)) })
        val a = at(1, "a")
        val b = at(4, "profile", "b")
        val c = at(0, "c")
        val d = at(2, "d")
        val e = at(4, "e")
        val f = at(3, "f")
        val merged = mergeObservations(listOf(listOf(a, b, c), emptyList(), listOf(d, e), listOf(f)))
        assertEquals(listOf(a, d, f, b, c, e).flatMap { it.items }, merged)
    }

    @Test
    fun `one transaction commits four sources and a late completion survives restart and clock rollback`() = runBlocking {
        val file = dir.resolve("db").toString()
        val db = openDatabase(file)
        val chat = ChatEventRepository(db)
        val tasks = BackgroundTaskRepository(db)
        val clock = object : Clock { override fun now() = Instant.fromEpochSeconds(30) }
        val mail = AgentMessageRepository(db, clock)
        val runtime = RuntimeEventRepository(db)
        val owner = "owner"
        val room = "telegram:room"
        val early = Instant.fromEpochSeconds(1)
        val slow = tasks.insertRunning(owner, "slow", early)
        val fast = tasks.insertRunning(owner, "fast", early)
        tasks.markFinished(fast, BackgroundTaskStatus.COMPLETED, Instant.fromEpochSeconds(20), "fast-result", null)
        mail.insert("child", owner, AgentMessageType.MESSAGE, "child-mail")
        runtime.insert(owner, RuntimeEventPayload.Raw("notice", "early-event"), Instant.fromEpochSeconds(10))
        chat.write {
            archive(ChatEvent(room, Instant.fromEpochSeconds(40), early,
                ChatEventPayload.Message("100", listOf(ChatContent.Text("last-chat")), ChatUser("7", "Alice", false))))
        }
        val llm = scriptedLlm { _, _ -> listOf(inputMessage("assistant", "ok").toJson()) }
        val spec = AgentSpec("fake", room, itemRenderer = ChatRenderer, backgroundThreshold = 1.seconds,
            subagents = SubagentSpec(systemPrompt = { "" }, tools = { emptyList() }, compaction = AgentCompactionSpec(500, 100)))
        var ack = 0L
        AgentRegistry(db, mapOf("fake" to llm), tasks, runtime, mail).use { registry ->
            val agent = registry.getOrCreate(owner) { spec }
            agent.mountObservation("chat", chat.observation(MessageIdMapper(room, false), ChatItemProjection()) { ack = it })
            DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
                connection.createStatement().use { sql ->
                    sql.execute("""CREATE TRIGGER fail_last BEFORE INSERT ON session_entries
                        WHEN NEW.payload LIKE '%last-chat%' BEGIN SELECT RAISE(ABORT, 'fail last'); END""")
                    assertEquals(RunEndReason.FAILED, agent.runAndAwait().reason)
                    assertEquals(0L, ack)
                    assertTrue(agent.session.history().isEmpty())
                    for (table in listOf("chat_observations", "observation_cursors")) {
                        assertEquals(0, sql.executeQuery("SELECT COUNT(*) FROM $table").use { it.getInt(1) })
                    }
                    sql.execute("DROP TRIGGER fail_last")
                }
            }
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            assertTrue(ack > 0)
            val raw = agent.session.history().map { (it.entry as Item).raw }
            val expected = listOf("meta", "early-event", "fast-result", "child-mail", "user_profile", "last-chat", "ok")
            assertEquals(expected.size, raw.size)
            expected.zip(raw).forEach { (text, item) -> assertContains(item, text) }
        }
        val reopened = openDatabase(file)
        val restored = BackgroundTaskRepository(reopened)
        restored.markFinished(slow, BackgroundTaskStatus.COMPLETED, early, "slow-result", null)
        assertEquals(listOf(fast, slow), restored.loadCompleted(owner).map { it.id })
        AgentRegistry(reopened, mapOf("fake" to llm), restored, RuntimeEventRepository(reopened),
            AgentMessageRepository(reopened)).use { registry ->
            val agent = registry.getOrCreate(owner) { spec }
            agent.mountObservation("chat", ChatEventRepository(reopened).observation(MessageIdMapper(room, false), ChatItemProjection()))
            assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason)
            val tail = SqliteSession(owner, reopened).history().drop(7).map { (it.entry as Item).raw }
            assertEquals(2, tail.size)
            assertContains(tail.first(), "slow-result")
            assertFalse("fast-result" in tail.first())
        }
    }
}
