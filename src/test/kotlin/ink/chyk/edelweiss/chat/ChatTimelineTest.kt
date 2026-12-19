package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.models.ChatContent.Text
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatEventPayload.Delete
import ink.chyk.edelweiss.adapter.models.ChatEventPayload.Edit
import ink.chyk.edelweiss.adapter.models.ChatEventPayload.Message
import ink.chyk.edelweiss.adapter.models.ChatEventPayload.Service
import ink.chyk.edelweiss.adapter.models.ChatServiceAction.ChatRenamed
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.AgentMessageType
import ink.chyk.edelweiss.agent.CompactionCheckpoint
import ink.chyk.edelweiss.agent.PersistentAgentMailboxStore
import ink.chyk.edelweiss.agent.PersistentStepJournal
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.AgentMessageRepository
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.ChatModeRepository
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import ink.chyk.edelweiss.database.repos.SequenceRepository
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.projector.ChatTimeline
import ink.chyk.edelweiss.projector.ContextNode
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.io.TempDir

class ChatTimelineTest {
    @TempDir lateinit var dir: Path
    private val path get() = dir.resolve("history.db").toString()
    private val alice = ChatUser("1", "Alice", false)
    private val now = Instant.fromEpochMilliseconds(100)
    private fun msg(id: String, text: String) = Message(id, listOf(Text(text)), alice)
    private fun edit(text: String) = Edit("A", listOf(Text(text)), emptyList(), alice)

    private fun AgentContext.Snapshot.text() = messages.filterIsInstance<LlmMessage.User>()
        .flatMap { it.content }.filterIsInstance<LlmInputContent.Text>().joinToString { it.text }

    private inner class Session(render: suspend () -> Unit = {}) {
        val db = openDatabase(path)
        private val sequences = SequenceRepository(db)
        val events = ChatEventRepository(db, sequences)
        val timeline = ChatTimeline("room")
        val inbox = AgentInboxTimeline("chat:room", null, PersistentAgentMailboxStore(AgentMessageRepository(db)))
        val context = AgentContext(
            "chat:room", listOf(timeline, inbox), PersistentStepJournal("chat:room", AgentStepRepository(db)),
            sequences, progress = sequences.progress,
            captureSystemPrompt = {
                val title = timeline.compactedTitle.orEmpty()
                suspend {
                    render()
                    title
                }
            },
            compactionRepository = AgentCompactionRepository(db),
            restoreSources = {
                events.restore(timeline, it, BlockedUserPolicy(emptyMap()))
                inbox.restore(it)
            },
            persistState = { events.saveTitle(timeline, it) },
            currentModelName = "test",
        )

        suspend fun post(payload: ChatEventPayload, onCommit: () -> Unit = {}) =
            context.withHistoryLock {
                events.append(ChatEvent("room", now, now, payload), timeline, context.readUpToSeq, onCommit)
            }

        fun nodes() = timeline.snapshot().nodes
    }

    //region 快照与并发写入

    @Test
    fun `snapshot cannot skip an arrival still being committed`(): Unit = runBlocking {
        val s = Session()
        val snapshot = s.context.withHistoryLock {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { s.context.snapshot() }
            s.inbox.deliver("sa-1", AgentMessageType.RESULT, "weather")
            pending
        }
        val input = snapshot.await()
        assertEquals(1L, input.readUpToSeq)
        assertContains(input.text(), "weather")
    }

    @Test
    fun `late mail stays after the step that was in flight even across a restart`(): Unit = runBlocking {
        val s = Session()
        s.post(msg("A", "question"))
        val snapshot = s.context.snapshot()
        s.context.withHistoryLock {
            s.inbox.deliver("sa-1", AgentMessageType.RESULT, "answer")
        }
        val step = s.context.beginStep(snapshot, "test", listOf(LlmOutputContent.Text("checking")), LlmUsage())
        s.context.completeStep(step, emptyList())
        s.context.markHandled(snapshot.readUpToSeq)
        val restored = Session()
        val history = restored.context.readForCompaction()
        assertEquals(listOf(1L, 2L, 3L), history.entries.map { it.seq })
        assertEquals(1L, history.readUpToSeq)
        assertEquals(1L, restored.context.handledUpToSeq)
        restored.context.applyCompaction(CompactionCheckpoint("chat:room", 1, "summary", now))
        val after = Session()
        assertEquals(listOf(2L, 3L), after.context.readForCompaction().entries.map { it.seq })
        assertContains(after.context.snapshot().text(), "answer")
    }

    @Test
    fun `late echo updates only the active history and deduplication stops at the cutoff`(): Unit = runBlocking {
        val s = Session()
        val message = msg("A", "echo")
        s.post(message)
        val snapshot = s.context.snapshot()
        assertNull(s.post(message.copy(isMyself = true, isSelfSent = true)).messageSeq)
        assertContains(snapshot.text(), "echo")
        assertTrue(s.context.snapshot().messages.isEmpty())
        s.context.applyCompaction(CompactionCheckpoint("chat:room", 1, "summary", now))
        assertNotNull(s.post(message).messageSeq)
    }

    @Test
    fun `the edit during rendering cannot overwrite what the snapshot already read`(): Unit = runBlocking {
        val rendering = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val session = Session {
            rendering.complete(Unit)
            finish.await()
        }
        session.post(msg("A", "上海"))
        session.post(edit("北京"))
        val snapshot = async { session.context.snapshot() }
        try {
            withTimeout(5000) {
                rendering.await()
                session.post(edit("南京"))
            }
            session.post(msg("B", "插话"))
            session.post(edit("杭州"))
        } finally {
            finish.complete(Unit)
        }
        assertContains(snapshot.await().text(), "北京")
        assertEquals(listOf(1L, 4L, 5L), session.nodes().map { it.seq })
        assertEquals(listOf(Text("杭州")), assertIs<ContextNode.MessageEdited>(session.nodes().last()).content)
        val restored = Session()
        restored.context.restore()
        assertEquals(session.nodes(), restored.nodes())
        assertEquals(1L, restored.context.readUpToSeq)
        assertEquals(0L, restored.context.handledUpToSeq)
        restored.post(Delete("A"))
        assertEquals(listOf(1L, 4L, 6L), restored.nodes().map { it.seq })
        assertIs<ContextNode.MessageDeleted>(restored.nodes().last())
    }

    //endregion

    //region 持久化与恢复

    @Test
    fun `rollback leaves no event or gap and withdrawal clears search text without changing previews`(): Unit = runBlocking {
        val s = Session()
        val inbox = OneBotInboxRepository(s.db) { event, acknowledge -> s.post(event.payload, acknowledge) }
        val id = inbox.append("room", buildJsonObject {}, now)
        val event = ChatEvent("room", now, now, msg("A", "上海"))
        assertFailsWith<IllegalStateException> { inbox.commit(id + 1, event) }
        assertEquals(id, inbox.head("room")?.id)
        inbox.commit(id, event)
        assertNull(inbox.head("room"))
        s.post(msg("B", "同去").copy(replyToMessageId = "A"))
        s.post(edit("北京"))
        s.post(Delete("A"))
        val input = s.context.snapshot()
        assertEquals(3L, input.seq)
        assertContains(input.text(), "上海")
        assertFalse("北京" in input.text())
        assertEquals(4, s.events.load("room").size)
        DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().executeQuery("SELECT text FROM chat_timeline WHERE seq=1").use {
                assertTrue(it.next())
                assertNull(it.getString(1))
            }
        }
    }

    @Test
    fun `checkpoint takes the title at its cutoff and leaves later changes and receipts intact`(): Unit = runBlocking {
        val s = Session()
        s.post(Service(ChatRenamed("A")))
        s.post(msg("A", "旧正文"))
        s.post(Service(ChatRenamed("B")))
        val input = s.context.snapshot()
        assertEquals("A", input.system)
        s.context.markHandled(input.readUpToSeq)
        s.post(Service(ChatRenamed("C")))
        s.context.applyCompaction(CompactionCheckpoint("chat:room", 3, "summary", now))
        val restored = Session()
        restored.context.restore()
        assertEquals(3L, restored.context.handledUpToSeq)
        assertEquals("C", restored.timeline.currentTitle)
        restored.post(msg("B", "reply").copy(replyToMessageId = "A", replyQuoteText = "旧正文"))
        restored.post(edit("补充"))
        val next = restored.context.snapshot()
        assertEquals("B", next.system)
        assertFalse("旧正文" in next.text())
        assertContains(next.text(), "补充")
        assertContains(next.text(), "summary")
        assertContains(next.text(), "<in-reply-to id=\"A\"/>")
    }

    @Test
    fun `migrated edits keep old positions and the next edit cannot rewrite them`(): Unit = runBlocking {
        DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().use {
                it.execute("PRAGMA user_version=2")
                it.execute("CREATE TABLE clock(id INTEGER PRIMARY KEY,last_seq BIGINT NOT NULL)")
                it.execute("INSERT INTO clock VALUES(1,10)")
                it.execute("CREATE TABLE chat_modes(chat_id TEXT PRIMARY KEY,offline INTEGER NOT NULL)")
                it.execute("INSERT INTO chat_modes VALUES('room',1)")
                it.execute("CREATE TABLE agent_compactions(agent_id TEXT PRIMARY KEY,cutoff_seq BIGINT,cursors_json TEXT NOT NULL,states_json TEXT NOT NULL,summary TEXT,updated_at_ms BIGINT)")
                it.execute("INSERT INTO agent_compactions VALUES('chat:room',1,'{}','{}','summary',100)")
                it.execute("CREATE TABLE chat_events(id INTEGER PRIMARY KEY AUTOINCREMENT,seq BIGINT NOT NULL,chat_id TEXT,message_id TEXT,received_at_ms BIGINT,occurred_at_ms BIGINT,text TEXT,payload TEXT)")
                it.execute("CREATE INDEX old_seq ON chat_events(chat_id,seq)")
            }
            db.prepareStatement("INSERT INTO chat_events VALUES(NULL,?,'room','A',100,100,NULL,?)").use {
                for ((seq, payload) in listOf(2L to msg("A", "上海"), 6L to edit("北京"))) {
                    it.setLong(1, seq)
                    it.setString(2, Json.encodeToString<ChatEventPayload>(payload))
                    it.executeUpdate()
                }
            }
        }
        val s = Session()
        assertEquals(1L, s.context.restore()?.cutoffSeq)
        assertTrue(ChatModeRepository(s.db).load("room"))
        assertEquals(10L, s.context.readUpToSeq)
        assertEquals(10L, s.context.handledUpToSeq)
        s.post(edit("杭州"))
        assertEquals(listOf(2L, 11L), s.nodes().map { it.seq })
        assertContains(s.context.snapshot().text(), "北京")
        val again = Session()
        again.context.restore()
        assertEquals(s.nodes(), again.nodes())
    }

    //endregion
}
