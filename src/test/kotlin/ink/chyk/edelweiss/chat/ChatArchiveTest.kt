package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent.Command
import ink.chyk.edelweiss.chat.model.ChatContent.Text
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Delete
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Edit
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Message
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.Observed
import ink.chyk.edelweiss.chat.model.SenderObservation
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.tools.ChatImageLoader
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.config.MediaCacheConfig
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.OneBotConfig
import ink.chyk.edelweiss.database.openDatabase
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

class ChatArchiveTest {
    @TempDir lateinit var dir: Path
    private val path get() = dir.resolve("history.db").toString()
    private val alice = ChatUser("1", "Alice", false)
    private val now = Instant.fromEpochMilliseconds(100)
    private fun msg(id: String, text: String) = Message(id, listOf(Text(text)), alice)
    private fun edit(text: String) = Edit("A", listOf(Text(text)), emptyList(), alice)

    @Test
    fun `archive keeps sender snapshots across missing fields explicit clears and restarts`() = runBlocking {
        val first = ChatEventRepository(openDatabase(path))
        val known = alice.copy(tag = "萌新", role = "admin")
        fun event(payload: ChatEventPayload) = ChatEvent("room", now, now, payload)
        first.write {
            archive(event(msg("1", "hello").copy(sender = known)))
            archive(event(msg("2", "again").copy(senderObservation = SenderObservation())))
        }

        val reopened = ChatEventRepository(openDatabase(path))
        val clear = SenderObservation(role = Observed.Known(null))
        reopened.write {
            archive(event(Edit("2", listOf(Text("edited")), emptyList(), alice, clear)))
            archive(event(msg("3", "later").copy(senderObservation = SenderObservation())))
            archive(event(msg("4", "elsewhere").copy(senderObservation = SenderObservation())).copy(chatId = "other"))
        }
        val users = reopened.load("room").map {
            when (val payload = it.payload) {
                is Message -> payload.sender
                is Edit -> payload.sender
                else -> error("Unexpected event: $payload")
            }
        }
        val demoted = known.copy(role = null)
        assertEquals(listOf<ChatUser?>(known, known, demoted, demoted), users)
        assertEquals(alice, (reopened.load("other").single().payload as Message).sender)
    }

    private val chatId = "onebot:123"

    private suspend fun withSession(
        blocked: List<String> = emptyList(),
        block: suspend (EdelweissApp, ChatSession) -> Unit,
    ) = EdelweissApp(
        AppConfig(
            models = mapOf("primary" to ModelConfig("http://localhost", "test", "test")),
            database = DatabaseConfig(path),
            mediaCache = MediaCacheConfig(dir.resolve("media").toString()),
            onebot = OneBotConfig("test"),
            chats = mapOf(chatId to ChatConfig(blockedUserIds = blocked)),
        ),
    ).use { app ->
        app.chatSessionRegistry.start()
        block(app, assertNotNull(app.chatSessionRegistry.find(chatId)))
    }

    @Test
    fun `inspect commands and echoed links are acknowledged without entering the archive`(): Unit = runBlocking {
        withSession { _, session ->
            var acknowledged = 0
            val link = "https://example.org/?node=chat%3Aonebot%3A123#inspect=" + "x".repeat(43)
            val messages = listOf(
                Message("1", listOf(Command("inspect")), alice),
                msg("2", "/inspect"),
                msg("3", link).copy(isSelfSent = true),
                Message("4", listOf(ink.chyk.edelweiss.chat.model.ChatContent.Link(link, listOf(Text("查看")))), isMyself = true),
            )
            for (payload in messages) session.accept(ChatEvent(chatId, now, now, payload)) { acknowledged++ }
            assertEquals(4, acknowledged)
            DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
                db.createStatement().executeQuery("SELECT count(*) FROM chat_events").use {
                    assertTrue(it.next())
                    assertEquals(0, it.getInt(1))
                }
            }
        }
    }

    @Test
    fun `edits duplicates and own messages cannot undo a queued offline command`(): Unit = runBlocking {
        withSession { app, session ->
            val offline = Message("A", listOf(Command("offline")), alice)
            val online = offline.copy(content = listOf(Command("online")))
            fun event(payload: ChatEventPayload) = ChatEvent(chatId, now, now, payload)

            session.accept(event(offline))
            session.accept(event(Edit("A", online.content, emptyList(), alice)))
            session.accept(event(online))
            session.accept(event(online.copy(messageId = "B", isMyself = true)))
            session.accept(event(online.copy(messageId = "C", isSelfSent = true)))
            app.chatSessionRegistry.stop()
            assertTrue(app.chatModes.load(chatId))
            assertEquals(5, app.chatEvents.load(chatId).size)
        }
    }

    @Test
    fun `a message following a rename still delivers its command`(): Unit = runBlocking {
        withSession { app, session ->
            session.accept(ChatEvent(chatId, now, now, msg("A", "早")))
            val renamed = Message("B", listOf(Text("/offline")), alice.copy(displayName = "Alicia"))
            session.accept(ChatEvent(chatId, now, now, renamed))
            app.chatSessionRegistry.stop()
            assertTrue(app.chatModes.load(chatId))
        }
    }

    @Test
    fun `duplicate delivery cannot revert edited attachments for downloads or image reading`(): Unit = runBlocking {
        withSession { app, session ->
            suspend fun photo(text: String) = ChatAttachment(
                type = ChatAttachmentType.PHOTO,
                mediaId = app.mediaCache.put(text.encodeToByteArray()).value,
            )
            val original = ChatEvent(chatId, now, now, msg("A", "photo").copy(attachments = listOf(photo("first"))))
            val replacement = photo("edited")
            session.accept(original)
            session.accept(original.copy(payload = edit("changed").copy(attachments = listOf(replacement))))
            session.accept(original)
            session.accept(original.copy(payload = ChatEventPayload.Reaction("A", "👍", 1, alice)))

            val path = dir.resolve("download")
            val download = session.tools.single { it.name == "download_attachment" }
            val result = download.execute(buildJsonObject {
                put("file_id", "2:0")
                put("path", path.toString())
            })
            assertFalse(result.isError)
            assertEquals("edited", path.readText())

            val loader = ChatImageLoader(
                session.chatId, session.adapter, app.chatEvents, app.mediaCache, session.workspaceRuntime,
                instantView = null, instantViewImages = app.instantViewImages,
            )
            assertEquals("first", loader.load("1:0", null, null).readBytes().decodeToString())
            val image = loader.load("2:0", null, null)
            assertEquals(replacement.mediaId, image.sha256())
            assertEquals("edited", image.readBytes().decodeToString())
        }
    }

    @Test
    fun `edits move the content pointer while references and attachments retain their versions`() = runBlocking {
        val repo = ChatEventRepository(openDatabase(path))
        val chat = "qqbot:group:first"
        val ids = MessageIdMapper(chat, usesShortIds = true)
        val file = ChatAttachment(ChatAttachmentType.PHOTO, mediaId = "first")
        val original = msg("A", "first").copy(attachments = listOf(file))
        val edited = edit("second").copy(attachments = listOf(file.copy(mediaId = "second")))
        val reply = msg("B", "reply").copy(replyToMessageId = "A")
        fun event(p: ChatEventPayload) = ChatEvent(chat, now, now, p)
        val (first, second, ref) = repo.write {
            val a = archive(event(original))
            val b = archive(event(edited))
            val duplicate = archive(event(original.copy(isMyself = true)))
            assertFalse(duplicate.isNewMessage)
            assertEquals(a.messageRowId, b.messageRowId)
            Triple(a, b, archive(event(reply)))
        }
        assertEquals(true, repo.isMessageFromMyself(chat, "A"))
        assertEquals(listOf(Text("second")), ref.preview?.content)
        assertEquals(first.messageRowId, ref.targetRowId)
        repo.write {
            archive(event(edit("third")))
            archive(event(Delete("A")))
        }
        assertEquals(listOf(Text("second")), ref.preview?.content)
        val restored = ChatEventRepository(openDatabase(path))
        assertTrue(restored.review(chat, "A", 1).isEmpty())
        val short = ids.modelVisibleId("A", first.messageRowId)
        assertEquals("A", ids.platformId(short, restored))
        assertNull(MessageIdMapper("qqbot:other", usesShortIds = true).platformId(short, restored))
        assertEquals("first", restored.attachment(chat, first.eventId, 0)?.mediaId)
        assertEquals("second", restored.attachment(chat, second.eventId, 0)?.mediaId)
        assertNull(restored.attachment("another", first.eventId, 0))
        val blocked = BlockedUserPolicy(mapOf(chat to listOf(alice.id)))
        assertNull(ChatEventRepository(openDatabase(path), blocked).attachment(chat, second.eventId, 0))
    }

    @Test
    fun `rollback leaves neither the original nor its index behind`() = runBlocking {
        val repo = ChatEventRepository(openDatabase(path))
        val original = ChatEvent("room", now, now, msg("A", "text"))
        assertFailsWith<IllegalStateException> {
            repo.write { archive(original); error("abort") }
        }
        assertTrue(repo.load("room").isEmpty())
        assertTrue(repo.write { archive(original).isNewMessage })
    }
}
