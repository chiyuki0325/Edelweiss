package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.agent.ObservationSources
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.scriptedLlm
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent.AttachmentRef
import ink.chyk.edelweiss.chat.model.ChatContent.Text
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Delete
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Edit
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Message
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Service
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatServiceAction.ChatRenamed
import ink.chyk.edelweiss.chat.model.ChatServiceAction.MessagePinned
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.config.DebounceConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.responses.ContentItem.InputText
import ink.chyk.edelweiss.llm.responses.ContentItem.OutputText
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.time.ZoneId
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir

class ChatObservationTest {
    @TempDir lateinit var dir: Path
    private val file get() = dir.resolve("chat.db").toString()
    private val room = "qqbot:group:test"
    private val ids = MessageIdMapper(room, usesShortIds = true)
    private val alice = ChatUser("a", "Alice", false, tag = "owner")
    private val bob = ChatUser("b", "Bob", false)
    private val now = Instant.fromEpochSeconds(1)
    private val db by lazy { openDatabase(file) }
    private val archive by lazy { ChatEventRepository(db) }

    private suspend fun ObservationSource.collectInto(session: SqliteSession) {
        ObservationSources().apply { mount("chat", this@collectInto) }.observe(session)
    }

    private fun message(id: String, text: String) = Message(id, listOf(Text(text)), alice)
    private suspend fun post(payload: ChatEventPayload) = archive.write {
        archive(ChatEvent(room, now, now, payload))
    }

    private suspend fun SqliteSession.texts() = history().mapNotNull { record ->
        val message = ChatRenderer.render(record.entry as? ApplicationItem ?: return@mapNotNull null)
        assertEquals("user", message.role)
        (message.content.single() as InputText).text
    }

    @Test
    fun `short identities distinguish names and survive a first reaction followed by rename and restart`() = runBlocking {
        val session = SqliteSession("short", db)
        val other = ChatUser("openid-never-show", "Alice", false)
        post(message("1", "first"))
        post(ChatEventPayload.Reaction("1", "!", 1, other))
        post(Service(ChatServiceAction.MembersJoined(listOf(other.copy(displayName = other.id)))))
        archive.observation(ids, ChatItemProjection()).collectInto(session)
        val xml = session.texts()
        assertContains(xml[1], """uid="u1"""")
        assertContains(xml[2], """sender="Alice (u1)"""")
        assertContains(xml[3], """sender="Alice (u2)"""")
        assertContains(xml[4], """members="u2"""")
        post(message("2", "second").copy(sender = other, replyToMessageId = "1"))
        post(message("3", "third").copy(sender = other.copy(displayName = "Carol")))
        val reopened = openDatabase(file)
        val restored = SqliteSession("short", reopened)
        ChatEventRepository(reopened).observation(ids, ChatItemProjection()).collectInto(restored)
        val history = restored.texts()
        assertContains(history[5], """uid="u2"""")
        assertContains(history[6], """sender="Alice (u2)"""")
        assertContains(history[6], """<in-reply-to id="m1" sender="Alice (u1)"""")
        assertContains(history[7], """<user-updated uid="u2"""")
        assertContains(history[8], """sender="Carol (u2)"""")
        assertFalse(history.any { other.id in it })
    }

    @Test
    fun `native identities use the handle or the platform user id`() = runBlocking {
        val session = SqliteSession("native", db)
        post(message("1", "first"))
        post(message("2", "second").copy(sender = bob.copy(username = "Bob")))
        archive.observation(MessageIdMapper(room, usesShortIds = false), ChatItemProjection()).collectInto(session)
        val history = session.texts()
        assertContains(history[1], """uid="a"""")
        assertContains(history[2], """id="1" sender="Alice (a)"""")
        assertContains(history[4], """sender="Bob (@Bob)"""")
    }

    @Test
    fun `one observation spanning the fall back keeps both offsets and the observed sender after restart`() = runBlocking {
        val session = SqliteSession("fall", db)
        val projection = ChatItemProjection(ZoneId.of("America/New_York"), mapOf("a" to "白露"))
        for ((i, instant) in listOf("2026-11-01T05:59:59Z", "2026-11-01T06:00:00Z").withIndex()) {
            val at = Instant.parse(instant)
            val payload = message("$i", "收到").copy(sender = alice.copy(username = "bailu"))
            archive.write { archive(ChatEvent(room, at, at, payload)) }
        }
        archive.observation(ids, projection).collectInto(session)
        val before = session.context("fake").input(ChatRenderer)
        val restored = SqliteSession("fall", openDatabase(file))
        val history = restored.history()
        val first = history[2].entry as ApplicationItem
        assertEquals("chat_item", first.type)
        val json = Json.parseToJsonElement(first.raw).jsonObject
        assertEquals(setOf("type", "id", "sender", "time", "text"), json.keys)
        assertEquals("白露 (@bailu)", json.getValue("sender").jsonPrimitive.content)
        assertEquals("收到", json.getValue("text").jsonPrimitive.content)
        assertEquals("2026-11-01T01:59:59-04:00", json.getValue("time").jsonPrimitive.content)
        assertContains(restored.texts().first(), """timezone="America/New_York"""")
        assertContains(restored.texts()[2], """time="20261101T015959-0400"""")
        assertContains(restored.texts().last(), """time="20261101T010000-0500"""")
        assertEquals(before, restored.context("fake").input(ChatRenderer))
        val replacement = listOf(history.first().entry as ApplicationItem, ModelItem.of(inputMessage("user", "summary")))
        restored.compact(history[2].id, replacement)
        val compacted = SqliteSession("fall", openDatabase(file)).context("fake")
        val input = Json.parseToJsonElement(compacted.input(ChatRenderer).toString()).jsonArray
        assertEquals(listOf(before.first(), inputMessage("user", "summary").toJson(), before.last()), input.toList())
    }

    @Test
    fun `reply truncation precedes XML escaping and mixed content preserves its boundaries`() = runBlocking {
        val session = SqliteSession("mixed", db)
        val prefix = "&".repeat(99) + "🐈"
        post(message("1", prefix + "hidden"))
        val file = ChatAttachment(ChatAttachmentType.PHOTO, mediaId = "secret", altText = "a < b")
        post(message("2", "").copy(
            replyToMessageId = "1",
            content = listOf(Text("\na\n</message>"), AttachmentRef(0), Text("b")),
            attachments = listOf(file),
        ))
        archive.observation(ids, ChatItemProjection()).collectInto(session)
        val item = session.history().last().entry as ApplicationItem
        assertFalse("secret" in item.raw || "hidden" in item.raw || "&amp;" in item.raw)
        val xml = session.texts().last()
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.byteInputStream()).documentElement
        assertEquals(prefix + "…", root.firstChild.textContent)
        assertEquals("\n\na\n</message>", root.childNodes.item(1).textContent)
        assertEquals("a < b", root.childNodes.item(2).textContent)
        assertEquals("b", root.lastChild.textContent)
    }

    @Test
    fun `independent observations fold only unseen changes and preserve the version seen by a reply`() = runBlocking {
        val observe = archive.observation(ids, ChatItemProjection())
        val awake = SqliteSession("awake", db)
        val asleep = SqliteSession("asleep", db)
        post(Service(ChatRenamed("Group")))
        post(message("a", "original"))
        assertTrue(awake.history().isEmpty())
        observe.collectInto(awake)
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
        observe.collectInto(awake)
        observe.collectInto(asleep)
        val later = awake.texts()
        assertEquals(first, later.take(first.size))
        assertEquals(7, later.size)
        assertContains(later[4], """<in-reply-to id="m1"""")
        assertContains(later[4], ">middle</in-reply-to>\nreply</message>")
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
        val observe = archive.observation(ids, ChatItemProjection())
        val a = SqliteSession("a", db)
        val b = SqliteSession("b", db)
        post(message("1", "one"))
        observe.collectInto(a)
        observe.collectInto(b)
        a.compact(a.history()[1].id, listOf(ModelItem.of(inputMessage("user", "summary"))))
        observe.collectInto(a)
        val reopened = openDatabase(file)
        val restored = SqliteSession("a", reopened)
        val read = ChatEventRepository(reopened).observation(ids, ChatItemProjection())
        post(message("2", "two").copy(sender = alice.copy(tag = null)))
        read.collectInto(restored)
        observe.collectInto(b)
        assertContains(restored.texts()[3], "<user-profile")
        assertContains(b.texts()[3], """from-tag="owner"""")
        post(message("3", "three").copy(sender = alice.copy(tag = null)))
        observe.collectInto(a)
        read.collectInto(restored)
        assertEquals(6, restored.texts().size)
        assertEquals(1, restored.texts().count { "<meta " in it })
    }

    @Test
    fun `blocking affects only later observations including old previews and senderless edits`() = runBlocking {
        val session = SqliteSession("a", db)
        post(message("1", "private"))
        archive.observation(ids, ChatItemProjection()).collectInto(session)
        val prefix = session.texts()
        post(Edit("1", listOf(Text("hidden")), emptyList()))
        post(message("2", "reply").copy(sender = bob, replyToMessageId = "1", replyQuoteText = "private"))
        post(message("3", "blocked"))
        post(message("4", "echo").copy(isSelfSent = true, sender = bob))
        post(ChatEventPayload.Reaction("2", "!", 1, alice))
        val policy = BlockedUserPolicy(mapOf(room to listOf(alice.id)))
        ChatEventRepository(db, policy).observation(ids, ChatItemProjection()).collectInto(session)
        val texts = session.texts()
        assertEquals(prefix, texts.take(prefix.size))
        val tail = texts.drop(prefix.size)
        assertEquals(3, tail.size)
        assertContains(tail[0], "Bob")
        assertContains(tail[1], "<in-reply-to id=\"m1\"/>\nreply</message>")
        assertContains(tail[2], """deleted="true"""")
        assertFalse(tail.any { "private" in it || "hidden" in it || "Alice" in it })
        archive.observation(ids, ChatItemProjection()).collectInto(session)
        assertEquals(texts, session.texts())
    }

    @Test
    fun `a failed Session insert rolls back cursor profiles and earlier items in the batch`() = runBlocking {
        val session = SqliteSession("test", db)
        val observe = archive.observation(ids, ChatItemProjection())
        post(message("1", "fail-me"))
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use {
                it.execute("""CREATE TRIGGER fail_batch BEFORE INSERT ON session_entries
                    WHEN NEW.payload LIKE '%fail-me%' BEGIN SELECT RAISE(ABORT, 'simulated failure'); END""")
                assertFailsWith<SQLException> { observe.collectInto(session) }
                assertTrue(session.history().isEmpty())
                it.execute("DROP TRIGGER fail_batch")
            }
        }
        observe.collectInto(session)
        assertEquals(3, session.texts().size)
        post(Delete("1"))
        post(message("2", "gone"))
        post(Delete("2"))
        observe.collectInto(session)
        assertContains(session.texts()[3], "<message-deleted")
        assertContains(session.texts()[4], """deleted="true"""")
    }

    @Test
    fun `editing a just observed reply discards the stale call and wakes the agent to read the correction`() = runBlocking {
        val wake = ChatWakeSource(DebounceConfig(initialDelayMs = 20))
        val observation = archive.observation(ids, ChatItemProjection(), wake::observedThrough)
        val original = post(message("a", "你又用这个技能吗"))
        val ended = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        lateinit var scheduler: ChatAgentScheduler
        val model = scriptedLlm { step, request ->
            requests += request.input.toString()
            if (step == 1) {
                val edit = post(Edit("a", listOf(Text("你有这个技能吗")), emptyList(), alice))
                scheduler.onEdit(edit.eventId, checkNotNull(edit.messageRowId))
                listOf(ResponseItem.FunctionCall("stale", "send_message", "{}").toJson())
            } else listOf(inputMessage("assistant", "fresh").toJson())
        }
        AgentRegistry(db, mapOf("fake" to model)).use { registry ->
            val agent = registry.getOrCreate("edit") {
                AgentSpec("fake", room, itemRenderer = ChatRenderer, hooks = {
                    listOf(StaleOutputHook(it, wake) { scheduler.chatActive() })
                })
            }
            agent.addEventListener {
                if (it is AgentEvent.StepCompleted && !it.discarded) ended.complete(Unit)
            }
            scheduler = ChatAgentScheduler(agent, wake, observation)
            scheduler.use {
                it.onMessage(ChatTrigger.Message(original.eventId, isReplied = true), original.messageRowId)
                withTimeout(5000) { ended.await() }
                assertEquals(2, requests.size)
                assertFalse("你有这个技能吗" in requests.first())
                assertContains(requests.last(), "你有这个技能吗")
                val items = agent.session.history().map { it.entry as Item }
                assertEquals(listOf("message", "message_edited", "message"), items.takeLast(3).map { it.itemType })
                assertContains(items[items.lastIndex - 2].raw, "你又用这个技能吗")
                assertFalse(items.any { item -> "stale" in item.raw })
            }
        }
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
                AgentSpec("fake", room, itemRenderer = ChatRenderer, observe = archive.observation(ids, ChatItemProjection()))
            }
            repeat(2) { assertEquals(RunEndReason.COMPLETED, agent.runAndAwait().reason) }
        }
        assertContains(requests[0], "first")
        assertFalse("second" in requests[0])
        assertContains(requests[1], "second")
        assertTrue(requests[1].indexOf("assistant") in 1 until requests[1].indexOf("second"))
    }
}
