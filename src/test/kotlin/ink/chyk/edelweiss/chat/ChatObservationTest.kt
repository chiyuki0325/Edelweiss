package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent.Text
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Delete
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Edit
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Message
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Service
import ink.chyk.edelweiss.chat.model.ChatServiceAction.ChatRenamed
import ink.chyk.edelweiss.chat.model.ChatServiceAction.MessagePinned
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.responses.ContentItem.InputText
import ink.chyk.edelweiss.llm.responses.ContentItem.OutputText
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class ChatObservationTest {
    @TempDir lateinit var dir: Path
    private val file get() = dir.resolve("chat.db").toString()
    private val room = "qqbot:group:test"
    private val alice = ChatUser("a", "Alice", false, tag = "owner")
    private val bob = ChatUser("b", "Bob", false)
    private val now = Instant.fromEpochSeconds(1)
    private val db by lazy { openDatabase(file) }
    private val archive by lazy { ChatEventRepository(db) }

    private fun message(id: String, text: String) = Message(id, listOf(Text(text)), alice)
    private suspend fun post(payload: ChatEventPayload) = archive.write {
        archive(ChatEvent(room, now, now, payload))
    }

    private suspend fun SqliteSession.texts() = history().mapNotNull { record ->
        val message = (record.entry as? ModelItem)?.decode() as? ResponseItem.Message ?: return@mapNotNull null
        assertEquals("user", message.role)
        (message.content.single() as InputText).text
    }

    @Test
    fun `independent observations fold only unseen changes and preserve the version seen by a reply`() = runBlocking {
        val observe = archive.observation(room, ChatRenderer())
        val awake = SqliteSession("awake", db)
        val asleep = SqliteSession("asleep", db)
        post(Service(ChatRenamed("Group")))
        post(message("a", "original"))
        assertTrue(awake.history().isEmpty())
        observe.observe(awake)
        val first = awake.texts()
        assertEquals(4, first.size)
        assertContains(first[0], """chat-name="Group"""")
        assertContains(first[2], "<user-profile")
        assertContains(first[3], "original")
        post(Edit("a", listOf(Text("middle")), emptyList(), alice))
        post(message("b", "reply").copy(replyToMessageId = "a"))
        post(Service(MessagePinned("a")))
        val file = ChatAttachment(ChatAttachmentType.PHOTO, mediaId = "photo")
        val version = post(Edit("a", listOf(Text("final")), listOf(file), alice))
        post(message("a", "late duplicate"))
        observe.observe(awake)
        observe.observe(asleep)
        val later = awake.texts()
        assertEquals(first, later.take(first.size))
        assertEquals(7, later.size)
        assertContains(later[4], """<in-reply-to id="m1"""")
        assertContains(later[4], ">middle</in-reply-to>")
        assertContains(later[5], ">middle</message-pinned>")
        assertContains(later[6], """<message-edited id="m1"""")
        val folded = asleep.texts()
        assertEquals(6, folded.size)
        assertContains(folded[3], "final")
        assertContains(folded[3], """file-id="${version.eventId}:0"""")
        assertContains(folded[4], ">middle</in-reply-to>")
        assertFalse(folded.any { "original" in it || "late duplicate" in it })
    }

    @Test
    fun `only the compacted agent introduces a speaker again and restart keeps the new window`() = runBlocking {
        val observe = archive.observation(room, ChatRenderer())
        val a = SqliteSession("a", db)
        val b = SqliteSession("b", db)
        post(message("1", "one"))
        observe.observe(a)
        observe.observe(b)
        a.compact(a.history()[1].id, listOf(ModelItem.of(inputMessage("user", "summary"))))
        observe.observe(a)
        val reopened = openDatabase(file)
        val restored = SqliteSession("a", reopened)
        val read = ChatEventRepository(reopened).observation(room, ChatRenderer())
        post(message("2", "two").copy(sender = alice.copy(tag = null)))
        read.observe(restored)
        observe.observe(b)
        assertContains(restored.texts()[3], "<user-profile")
        assertContains(b.texts()[3], """from-tag="owner"""")
        post(message("3", "three").copy(sender = alice.copy(tag = null)))
        observe.observe(a)
        read.observe(restored)
        assertEquals(6, restored.texts().size)
        assertEquals(1, restored.texts().count { "<meta " in it })
    }

    @Test
    fun `blocking affects only later observations including old previews and senderless edits`() = runBlocking {
        val session = SqliteSession("a", db)
        post(message("1", "private"))
        archive.observation(room, ChatRenderer()).observe(session)
        val prefix = session.texts()
        post(Edit("1", listOf(Text("hidden")), emptyList()))
        post(message("2", "reply").copy(sender = bob, replyToMessageId = "1", replyQuoteText = "private"))
        post(message("3", "blocked"))
        post(message("4", "echo").copy(isSelfSent = true, sender = bob))
        post(ChatEventPayload.Reaction("2", "!", 1, alice))
        val policy = BlockedUserPolicy(mapOf(room to listOf(alice.id)))
        ChatEventRepository(db, policy).observation(room, ChatRenderer()).observe(session)
        val texts = session.texts()
        assertEquals(prefix, texts.take(prefix.size))
        val tail = texts.drop(prefix.size)
        assertEquals(3, tail.size)
        assertContains(tail[0], "Bob")
        assertContains(tail[1], """<in-reply-to id="m1"/>""")
        assertContains(tail[2], """deleted="true"""")
        assertFalse(tail.any { "private" in it || "hidden" in it || "Alice" in it })
        archive.observation(room, ChatRenderer()).observe(session)
        assertEquals(texts, session.texts())
    }

    @Test
    fun `a failed Session insert rolls back cursor profiles and earlier items in the batch`() = runBlocking {
        val session = SqliteSession("test", db)
        val observe = archive.observation(room, ChatRenderer())
        post(message("1", "fail-me"))
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use {
                it.execute("""CREATE TRIGGER fail_batch BEFORE INSERT ON session_entries
                    WHEN NEW.payload LIKE '%fail-me%' BEGIN SELECT RAISE(ABORT, 'simulated failure'); END""")
                assertFailsWith<SQLException> { observe.observe(session) }
                assertTrue(session.history().isEmpty())
                it.execute("DROP TRIGGER fail_batch")
            }
        }
        observe.observe(session)
        assertEquals(3, session.texts().size)
        post(Delete("1"))
        post(message("2", "gone"))
        post(Delete("2"))
        observe.observe(session)
        assertContains(session.texts()[3], "<message-deleted")
        assertContains(session.texts()[4], """deleted="true"""")
    }

    @Test
    fun `a message arriving during inference waits for the next observation`() = runBlocking {
        val requests = mutableListOf<String>()
        val reply = ResponseItem.Message("assistant", listOf(OutputText("ok")))
        val model = scriptedLlm { step, request ->
            requests.add(request.input.toString())
            if (step == 1) post(message("b", "second"))
            listOf(reply.toJson())
        }
        post(message("a", "first"))
        AgentRegistry(db, mapOf("fake" to model)).use { registry ->
            val agent = registry.getOrCreate("test") {
                AgentSpec("fake", room, observe = archive.observation(room, ChatRenderer())::observe)
            }
            repeat(2) { assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason) }
        }
        assertContains(requests[0], "first")
        assertFalse("second" in requests[0])
        assertContains(requests[1], "second")
        assertTrue(requests[1].indexOf("assistant") in 1 until requests[1].indexOf("second"))
    }
}
