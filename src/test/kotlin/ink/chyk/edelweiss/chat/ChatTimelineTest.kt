package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.compaction.CompactionCheckpoint
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.PersistentStepJournal
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.agent.subagent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent.AttachmentRef
import ink.chyk.edelweiss.chat.model.ChatContent.Command
import ink.chyk.edelweiss.chat.model.ChatContent.Text
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Delete
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Edit
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Message
import ink.chyk.edelweiss.chat.model.ChatEventPayload.Service
import ink.chyk.edelweiss.chat.model.ChatServiceAction.ChatRenamed
import ink.chyk.edelweiss.chat.model.ChatServiceAction.MembersJoined
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.Observed
import ink.chyk.edelweiss.chat.model.SenderObservation
import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.ChatProjector
import ink.chyk.edelweiss.chat.timeline.ChatRenderer
import ink.chyk.edelweiss.chat.timeline.ChatTimeline
import ink.chyk.edelweiss.chat.tools.ChatImageLoader
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.config.MediaCacheConfig
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.OneBotConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.history.HistoryQueryEnvironment
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import java.nio.file.Path
import java.sql.DriverManager
import java.time.ZoneId
import kotlin.io.path.readText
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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
        val inbox = AgentInboxTimeline("chat:room", null, AgentMessageRepository(db))
        val context = AgentContext(
            "chat:room", listOf(timeline, inbox), PersistentStepJournal("chat:room", AgentStepRepository(db)),
            sequences, progress = AgentProgressRepository(db, sequences),
            leadingEntries = { timeline.leadingEntries() },
            trailingPrompt = {
                render()
                null
            },
            compactionRepository = AgentCompactionRepository(db),
            restoreSources = {
                val history = events.loadHistory(timeline.chatId, it)
                timeline.restore(history.nodes, history.members, history.compactedTitle, history.currentTitle)
                inbox.restore(it)
            },
            persistState = { events.saveTitle(timeline.chatId, timeline.titleAt(it)) },
            currentModelName = "test",
        )

        suspend fun post(payload: ChatEventPayload) = context.withHistoryLock {
            val event = ChatEvent(timeline.chatId, now, now, payload)
            val mutation = events.write {
                val normalized = archive(event)
                val changes = ChatProjector(::nextSeq).project(normalized, timeline, context.readUpToSeq)
                apply(timeline.chatId, changes, timeline.compactedTitle)
                changes
            }
            timeline.apply(mutation)
            mutation
        }

        fun nodes() = timeline.snapshot()
    }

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
        assertEquals(demoted, reopened.loadHistory("room", 0).members.single())
    }

    @Test
    fun `pending messages exclude handled sent and withdrawn messages`(): Unit = runBlocking {
        val s = Session()
        s.post(msg("A", "handled"))
        val through = s.context.snapshot().readUpToSeq
        s.post(msg("B", "withdrawn"))
        s.post(msg("C", "pending"))
        s.post(msg("D", "sent").copy(isSelfSent = true))
        s.post(Delete("B"))
        assertEquals(1, s.timeline.messageActivity(through).pendingMessages)
        assertEquals(0, s.timeline.messageActivity(s.context.snapshot().readUpToSeq).pendingMessages)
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
        assertEquals(listOf(1L, 2L, 3L, 4L), history.entries.map { it.seq })
        assertEquals(2L, history.readUpToSeq)
        assertEquals(2L, restored.context.handledUpToSeq)
        restored.context.applyCompaction(CompactionCheckpoint("chat:room", 2, "summary", now))
        val after = Session()
        assertEquals(listOf(3L, 4L), after.context.readForCompaction().entries.map { it.seq })
        assertContains(after.context.snapshot().text(), "answer")
    }

    @Test
    fun `late echo updates only the active history and deduplication stops at the cutoff`(): Unit = runBlocking {
        val s = Session()
        val message = msg("A", "echo")
        s.post(message)
        val snapshot = s.context.snapshot()
        assertNull(s.post(message.copy(isMyself = true, isSelfSent = true)).newMessage)
        assertContains(snapshot.text(), "echo")
        assertFalse("echo" in s.context.snapshot().text())
        s.context.applyCompaction(CompactionCheckpoint("chat:room", 2, "summary", now))
        assertNotNull(s.post(message).newMessage)
    }

    @Test
    fun `review sees current text in original order and skips withdrawn messages without advancing receipts`(): Unit = runBlocking {
        val s = Session()
        s.post(msg("older", "早上好"))
        s.post(msg("A", "上海"))
        s.post(msg("B", "周末"))
        s.post(msg("C", "出发"))
        s.post(msg("echo", "回声").copy(isSelfSent = true))
        val frozen = s.context.snapshot()
        s.post(edit("北京"))
        fun recent() = s.timeline.recentExternalMessages(3).map { it.content.plainText() }

        assertEquals("北京", s.timeline.currentMessage("A")?.content?.plainText())
        assertEquals(listOf("北京", "周末", "出发"), recent())
        assertContains(frozen.text(), "上海")
        assertEquals(frozen.readUpToSeq, s.context.readUpToSeq)

        s.context.snapshot()
        s.post(Delete("A"))
        assertNull(s.timeline.currentMessage("A"))
        assertEquals(listOf("早上好", "周末", "出发"), recent())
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
        assertEquals(listOf(1L, 2L, 5L, 6L), session.nodes().map { it.seq })
        assertEquals(listOf(Text("杭州")), assertIs<ChatNode.MessageEdited>(session.nodes().last()).content)
        val restored = Session()
        restored.context.restore()
        assertEquals(session.nodes(), restored.nodes())
        assertEquals(2L, restored.context.readUpToSeq)
        assertEquals(0L, restored.context.handledUpToSeq)
        restored.post(Delete("A"))
        assertEquals(listOf(1L, 2L, 5L, 7L), restored.nodes().map { it.seq })
        assertIs<ChatNode.MessageDeleted>(restored.nodes().last())
    }

    //endregion

    //region 持久化与恢复

    @Test
    fun `QQ message references survive compaction and resolve only in their chat`(): Unit = runBlocking {
        val chat = "qqbot:group:first"
        val raw = "ROBOT1.0_long!"
        val repo = ChatEventRepository(openDatabase(path))
        val timeline = ChatTimeline(chat)
        val ids = timeline.messageIds
        val photo = ChatAttachment(type = ChatAttachmentType.PHOTO, mediaId = "photo")
        val nodes = listOf(
            ChatNode.Message(1, now, now, msg(raw, "photo").copy(attachments = listOf(photo))),
            ChatNode.Message(2, now, now, msg("second", "reply").copy(replyToMessageId = raw)),
            ChatNode.Reaction(3, now, now, ChatEventPayload.Reaction(raw, "👍", 1, alice)),
            ChatNode.MessageDeleted(4, now, now, "unknown"),
        )
        val mutation = ChatMutation(nodes)
        repo.write { apply(chat, mutation, null) }
        timeline.apply(mutation)
        fun rendered() = timeline.entries().flatMap { it.toMessages() }.filterIsInstance<LlmMessage.User>()
            .flatMap { it.content }.filterIsInstance<LlmInputContent.Text>().joinToString { it.text }
        assertContains(rendered(), """file-id="m1:0"""")
        timeline.compact(1)
        assertContains(rendered(), """<in-reply-to id="m1"""")
        assertContains(rendered(), """message_id="m1"""")
        assertContains(rendered(), """<message-deleted id="unknown"""")
        val restored = ChatEventRepository(openDatabase(path))
        assertEquals(raw, ids.platformId("m1", restored))
        assertNull(ids.platformId("m3", restored))
        assertNull(MessageIdMapper("qqbot:group:other").platformId("m1", restored))
        HistoryQueryEnvironment(Path.of(path), "chat:$chat", chat, emptyList(), ZoneId.of("UTC")).use { env ->
            val result = env.query("SELECT message_id, reply_to_message_id FROM chat_timeline ORDER BY seq")
            assertEquals(listOf("m1", "m2", "m1", "unknown"), result.rows.map { it.first().jsonPrimitive.content })
            assertEquals(result.rows[0][0], result.rows[1][1])
        }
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
    fun `inspect commands and echoed links are acknowledged without entering the chat timeline`(): Unit = runBlocking {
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
            assertTrue(session.recentHistory().isEmpty())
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
            assertTrue(session.recentHistory().any { it is ChatNode.UserUpdated })
            app.chatSessionRegistry.stop()
            assertTrue(app.chatModes.load(chatId))
        }
    }

    @Test
    fun `inline media keep file ids through insertion removal and reordering until the last version leaves context`(): Unit = runBlocking {
        val s = Session()
        fun photo(name: String) = ChatAttachment(
            ChatAttachmentType.PHOTO, altText = name, fileRef = buildJsonObject { put("mediaKey", "photo:$name") },
        )
        fun update(vararg names: String) = edit("").copy(
            content = names.indices.map(::AttachmentRef),
            attachments = names.map(::photo),
        )
        s.post(msg("A", "").copy(
            content = listOf(AttachmentRef(0), Text("between"), AttachmentRef(1)),
            attachments = listOf(photo("a"), photo("b")),
        ))
        val initial = s.context.snapshot()
        assertContains(initial.text(), """>a</image>between<image""")
        assertEquals(2, initial.text().split("file-id=").size - 1)

        s.post(update("x", "a", "b"))
        val inserted = assertIs<ChatNode.MessageEdited>(s.nodes().last())
        assertEquals(listOf(2, 0, 1).map(::AttachmentRef), inserted.content)
        assertEquals(listOf("a", "b", "x").map(::photo), s.events.loadMessageAttachments("room", "A"))
        s.context.snapshot()
        s.context.applyCompaction(CompactionCheckpoint("chat:room", initial.readUpToSeq, "summary", now))
        s.post(update("b", "x"))
        assertEquals(listOf(null, photo("b"), photo("x")), s.events.loadMessageAttachments("room", "A"))
        HistoryQueryEnvironment(Path.of(path), "chat:room", "room", emptyList(), ZoneId.of("UTC")).use { env ->
            val result = env.query("SELECT attachment_count FROM chat_timeline ORDER BY seq DESC LIMIT 1")
            assertEquals("2", result.rows.single().single().jsonPrimitive.content)
        }
        s.post(update("x", "b", "y"))
        assertEquals(listOf(null, photo("b"), photo("x"), photo("y")), s.events.loadMessageAttachments("room", "A"))
        val rendered = s.context.snapshot().text().substringAfterLast("<message-edited")
        assertEquals(listOf("2", "1", "3"), Regex("file-id=\"A:(\\d+)").findAll(rendered).map { it.groupValues[1] }.toList())
        s.context.applyCompaction(CompactionCheckpoint("chat:room", s.context.readUpToSeq, "summary", now))
        s.post(update("y"))
        assertEquals(listOf(photo("y")), s.events.loadMessageAttachments("room", "A"))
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
                put("file_id", "A:0")
                put("path", path.toString())
            })
            assertFalse(result.isError)
            assertEquals("edited", path.readText())

            val loader = ChatImageLoader(
                session.messageIds, session.adapter, app.chatEvents, app.mediaCache, session.workspaceRuntime,
                instantView = null, instantViewImages = app.instantViewImages,
            )
            val image = loader.load("A:0", null, null)
            assertEquals(replacement.mediaId, image.sha256())
            assertEquals("edited", image.readBytes().decodeToString())
        }
    }

    @Test
    fun `attachment lookup follows the projected version across reads and compaction`(): Unit = runBlocking {
        val s = Session()
        val original = ChatAttachment(ChatAttachmentType.DOCUMENT, fileName = "original")
        val edited = original.copy(fileName = "edited")
        val message = msg("A", "file").copy(attachments = listOf(original))
        s.post(message)
        assertEquals(listOf(original), s.events.loadMessageAttachments("room", "A"))
        s.context.snapshot()
        s.post(edit("changed").copy(attachments = listOf(edited)))
        s.post(message.copy(isMyself = true))
        assertEquals(listOf(edited), s.events.loadMessageAttachments("room", "A"))
        assertNull(s.events.loadMessageAttachments("another-room", "A"))

        val read = s.context.snapshot()
        s.context.applyCompaction(CompactionCheckpoint("chat:room", read.readUpToSeq, "summary", now))
        assertTrue(s.nodes().isEmpty())
        assertEquals(listOf(edited), s.events.loadMessageAttachments("room", "A"))
        s.post(edit("no attachments"))
        assertEquals(emptyList(), s.events.loadMessageAttachments("room", "A"))
    }

    @Test
    fun `withdrawn attachments are unavailable on both sides of the read boundary`(): Unit = runBlocking {
        val s = Session()
        val files = listOf(ChatAttachment(ChatAttachmentType.PHOTO, fileName = "photo"))
        s.post(msg("A", "read").copy(attachments = files))
        s.context.snapshot()
        s.post(msg("B", "unread").copy(attachments = files))
        s.post(Delete("A"))
        s.post(Delete("B"))
        assertNull(s.events.loadMessageAttachments("room", "A"))
        assertNull(s.events.loadMessageAttachments("room", "B"))
    }

    @Test
    fun `rollback leaves no event or gap and withdrawal clears search text without changing previews`(): Unit = runBlocking {
        withSession { app, session ->
            val inbox = app.oneBotInbox
            val id = inbox.append(chatId, buildJsonObject {}, now)
            val event = ChatEvent(chatId, now, now, msg("A", "上海"))
            assertFailsWith<IllegalStateException> {
                session.accept(event) {
                    inbox.deleteInTransaction(id)
                    error("rollback after acknowledgement")
                }
            }
            assertEquals(id, inbox.head(chatId)?.id)
            assertTrue(session.recentHistory().isEmpty())
            session.accept(event) { inbox.deleteInTransaction(id) }
            assertEquals(listOf(1L, 2L), session.recentHistory().map { it.seq })
            assertNull(inbox.head(chatId))
            session.accept(event.copy(payload = msg("B", "同去").copy(replyToMessageId = "A")))
            session.accept(event.copy(payload = edit("北京")))
            session.accept(event.copy(payload = Delete("A")))
            val history = session.recentHistory()
            assertEquals(listOf(1L, 2L, 3L), history.map { it.seq })
            val renderer = ChatRenderer()
            val rendered = history.mapNotNull { renderer.render(it, session.messageIds, null) }.flatMap { it.content }
                .filterIsInstance<LlmInputContent.Text>().joinToString { it.text }
            assertContains(rendered, "上海")
            assertFalse("北京" in rendered)
            assertEquals(4, app.chatEvents.load(chatId).size)
        }
        DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().executeQuery("SELECT text FROM chat_timeline WHERE seq=2").use {
                assertTrue(it.next())
                assertNull(it.getString(1))
            }
        }
    }

    @Test
    fun `a selected quote replaces the full reply preview`(): Unit = runBlocking {
        val s = Session()
        s.post(msg("A", "before <a&b> after"))
        s.post(msg("B", "reply").copy(replyToMessageId = "A", replyQuoteText = "<a&b>"))
        val reply = s.context.snapshot().text().substringAfter("<in-reply-to ").substringBefore("</in-reply-to>")
        assertContains(reply, """quoted="true">&lt;a&amp;b&gt;""")
        assertFalse("before" in reply || "after" in reply)
    }

    @Test
    fun `a newly blocked sender disappears from restored messages and reply previews`(): Unit = runBlocking {
        withSession { _, session ->
            session.accept(ChatEvent(chatId, now, now, msg("A", "上海")))
            val reply = msg("B", "同去").copy(sender = ChatUser("2", "Bob", false), replyToMessageId = "A")
            session.accept(ChatEvent(chatId, now, now, reply))
            assertNotNull(assertIs<ChatNode.Message>(session.recentHistory().last()).replyTarget)
        }
        withSession(blocked = listOf(alice.id)) { _, session ->
            val history = session.recentHistory()
            assertIs<ChatNode.BlockedMessage>(history.first())
            assertNull(assertIs<ChatNode.Message>(history.last()).replyTarget)
        }
    }

    @Test
    fun `checkpoint takes the title at its cutoff and leaves later changes and receipts intact`(): Unit = runBlocking {
        val s = Session()
        s.post(Service(ChatRenamed("A")))
        s.post(msg("A", "旧正文"))
        s.post(Service(ChatRenamed("B")))
        val input = s.context.snapshot()
        assertContains(input.text(), "<meta chat-id=\"room\" chat-name=\"A\"/>")
        assertFalse("chat-name=\"B\"" in input.text())
        s.context.markHandled(input.readUpToSeq)
        s.post(Service(ChatRenamed("C")))
        s.context.applyCompaction(CompactionCheckpoint("chat:room", 4, "summary", now))
        val restored = Session()
        restored.context.restore()
        assertEquals(4L, restored.context.handledUpToSeq)
        assertEquals("C", restored.timeline.currentTitle)
        restored.post(msg("B", "reply").copy(replyToMessageId = "A", replyQuoteText = "旧正文"))
        restored.post(edit("补充"))
        val next = restored.context.snapshot()
        val nextText = next.text()
        val metaIndex = nextText.indexOf("<meta chat-id=\"room\" chat-name=\"B\"/>")
        val summaryIndex = nextText.indexOf("<conversation-summary>")
        assertTrue(metaIndex >= 0 && summaryIndex > metaIndex)
        assertFalse("chat-name=\"C\"" in nextText)
        assertFalse("旧正文" in nextText)
        assertContains(nextText, "补充")
        assertContains(nextText, "summary")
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

    @Test
    fun `user profiles emit inline on participation, diff tag changes, and promote to leading across compaction and restart`(): Unit = runBlocking {
        val s = Session()
        val aliceV1 = ChatUser("1", "Alice", false, username = "alice", tag = "萌新", role = "admin")
        val aliceV2 = aliceV1.copy(tag = "大佬")
        val bob = ChatUser("2", "Bob", false, tag = "路人")

        // 加群事件不发 user-profile，只有参与发言才发。
        s.post(Service(MembersJoined(listOf(bob)), aliceV1))
        assertFalse("user-profile" in s.context.snapshot().text())

        // 首次发言走行内 user-profile，头部保持不动；再次发言无变更不重复发。
        s.post(Message("m1", listOf(Text("hi")), aliceV1))
        s.post(Message("m2", listOf(Text("again")), aliceV1))
        assertEquals(1, s.timeline.leadingEntries().size)
        val snap1 = s.context.snapshot()
        assertEquals(1, Regex("<user-profile\\b").findAll(snap1.text()).count())
        assertContains(snap1.text(), "<user-profile uid=\"1\" name=\"Alice\" username=\"alice\" tag=\"萌新\" role=\"admin\" t=")

        // 未观测到的字段（SenderObservation 默认 Unknown）不得覆盖已有 tag/role，也不应误发 user-updated。
        val nodeCountBeforeUnknown = s.nodes().size
        s.post(
            Message(
                "m2b",
                listOf(Text("partial")),
                aliceV1.copy(tag = null, role = null),
                senderObservation = SenderObservation(),
            ),
        )
        assertEquals(nodeCountBeforeUnknown + 1, s.nodes().size)
        assertIs<ChatNode.Message>(s.nodes().last())
        assertEquals("萌新", s.timeline.user("1")?.tag)
        assertEquals("admin", s.timeline.user("1")?.role)
        // 明确观测到 role 清空（Known(null)）而 tag 未知时，仅移除 role、保留 tag。
        s.post(
            Message(
                "m2c",
                listOf(Text("demoted")),
                aliceV1.copy(tag = null, role = null),
                senderObservation = SenderObservation(role = Observed.Known(null)),
            ),
        )
        assertEquals("萌新", s.timeline.user("1")?.tag)
        assertNull(s.timeline.user("1")?.role)
        // 恢复 admin，后续断言沿用原有序列。
        s.post(Message("m2d", listOf(Text("restored")), aliceV1))
        // 编辑消息带上新头衔时同样更新资料并产生 user-updated。
        s.post(Edit("m1", listOf(Text("hi edited")), emptyList(), aliceV1.copy(tag = "编辑头衔")))
        assertEquals("编辑头衔", s.timeline.user("1")?.tag)
        s.post(Message("m2e", listOf(Text("back to v1")), aliceV1))

        // 头衔变化产生 user-updated，只输出变化的字段；新用户参与走行内 user-profile，仍不改头部。
        s.post(Message("m3", listOf(Text("promoted")), aliceV2))
        val bobProfileMutation = s.post(Message("m4", listOf(Text("hello")), bob))
        s.post(Message("m5", listOf(Text("bob again")), bob))
        assertEquals(1, s.timeline.leadingEntries().size)
        val snap2 = s.context.snapshot()
        assertContains(snap2.text(), "from-tag=\"萌新\" to-tag=\"大佬\"/>")
        assertFalse("from-name=" in snap2.text())
        assertContains(snap2.text(), "<user-profile uid=\"2\" name=\"Bob\" tag=\"路人\" t=")

        // 压缩切掉 Alice 的早期消息和 UserProfile，但保留她的 UserUpdated 以及 Bob 的行内 UserProfile。
        val aliceUpdatedSeq = s.nodes().last { it is ChatNode.UserUpdated }.seq
        val cutoff1 = aliceUpdatedSeq - 1
        s.context.applyCompaction(CompactionCheckpoint("chat:room", cutoff1, "summary-1", now))

        val afterCompact1 = s.context.snapshot().text()
        val metaPos = afterCompact1.indexOf("<meta chat-id=\"room\"/>")
        val leadingAlicePos = afterCompact1.indexOf("<user-profile uid=\"1\" name=\"Alice\" username=\"alice\" tag=\"萌新\" role=\"admin\"/>")
        val summaryPos = afterCompact1.indexOf("<conversation-summary>")
        assertTrue(metaPos in 0..<leadingAlicePos && leadingAlicePos < summaryPos)
        // Bob 的行内 profile 仍在保留窗口内，不应重复出现在头部。
        assertEquals(1, Regex("<user-profile uid=\"2\"").findAll(afterCompact1).count())
        assertTrue(afterCompact1.indexOf("<user-profile uid=\"2\"") > summaryPos)

        // 重启后头部和窗口重建与压缩后完全一致。
        val restored = Session()
        restored.context.restore()
        assertEquals(afterCompact1, restored.context.snapshot().text())

        // 再次压缩切掉 Alice 的全部记录和 Bob 的行内 UserProfile，只保留 Bob 的 m5。
        val bobProfileSeq = bobProfileMutation.appended.first { it is ChatNode.UserProfile }.seq
        restored.context.applyCompaction(CompactionCheckpoint("chat:room", bobProfileSeq, "summary-2", now))
        val afterCompact2 = restored.context.snapshot().text()
        assertContains(afterCompact2, "<user-profile uid=\"2\" name=\"Bob\" tag=\"路人\"/>")
        assertFalse("<user-profile uid=\"1\"" in afterCompact2)

        // Alice 久未发言被压出窗口后再次发言（头衔已清空）：走新的行内 user-profile，不发 user-updated，不改头部。
        val leadingBeforeReturn = restored.timeline.leadingEntries().size
        restored.post(Message("m6", listOf(Text("back")), aliceV2.copy(tag = null)))
        assertEquals(leadingBeforeReturn, restored.timeline.leadingEntries().size)
        val returnSnap = restored.context.snapshot().text()
        assertContains(returnSnap, "<user-profile uid=\"1\" name=\"Alice\" username=\"alice\" role=\"admin\" t=")
        assertFalse("<user-updated" in returnSnap)
    }

    @Test
    fun `v3 database migrates user_renamed to user_updated and persists user tag and role`(): Unit = runBlocking {
        // 构造 v3 结构库（chat_users 无 tag/role，chat_timeline 为 payload + *_ms，含一条 user_renamed 记录）。
        val renamedPayload =
            """{"type":"user_renamed","seq":2,"receivedAt":"1970-01-01T00:00:00.100Z","occurredAt":"1970-01-01T00:00:00.100Z","previousUser":{"id":"1","displayName":"Alice","isBot":false},"currentUser":{"id":"1","displayName":"Alicia","isBot":false},"isMyself":false}"""
        val msgPayload = Json.encodeToString<ChatNode>(
            ChatNode.Message(3L, now, now, Message("m1", listOf(Text("hi")), ChatUser("1", "Alicia", false))),
        )
        DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().use { st ->
                st.execute("CREATE TABLE clock(id INT NOT NULL PRIMARY KEY, last_seq BIGINT NOT NULL)")
                st.execute("INSERT INTO clock(id, last_seq) VALUES(1, 3)")
                st.execute("CREATE TABLE chats(chat_id TEXT PRIMARY KEY, compacted_title TEXT NULL, current_title TEXT NULL, offline BOOLEAN DEFAULT 0 NOT NULL)")
                st.execute("INSERT INTO chats(chat_id, offline) VALUES('room', 0)")
                st.execute("CREATE TABLE chat_users(chat_id TEXT NOT NULL, user_id TEXT NOT NULL, display_name TEXT NOT NULL, username TEXT NULL, is_bot INTEGER NOT NULL, PRIMARY KEY(chat_id, user_id))")
                st.execute("INSERT INTO chat_users VALUES('room','1','Alicia',NULL,0)")
                st.execute("CREATE TABLE chat_timeline(seq BIGINT PRIMARY KEY, chat_id TEXT NOT NULL, message_id TEXT NULL, kind TEXT NOT NULL, received_at_ms BIGINT NOT NULL, occurred_at_ms BIGINT NOT NULL, text TEXT NULL, payload TEXT NOT NULL)")
                st.execute("CREATE TABLE agent_progress(agent_id TEXT PRIMARY KEY, read_up_to_seq BIGINT DEFAULT 0 NOT NULL, handled_up_to_seq BIGINT DEFAULT 0 NOT NULL)")
                st.execute("INSERT INTO agent_progress VALUES('chat:room', 3, 3)")
                st.execute("PRAGMA user_version = 3")
            }
            db.prepareStatement(
                "INSERT INTO chat_timeline(seq, chat_id, message_id, kind, received_at_ms, occurred_at_ms, text, payload) VALUES(?,?,?,?,?,?,?,?)",
            ).use { ps ->
                ps.setLong(1, 2L); ps.setString(2, "room"); ps.setString(3, null); ps.setString(4, "user_renamed")
                ps.setLong(5, 100L); ps.setLong(6, 100L); ps.setString(7, null); ps.setString(8, renamedPayload)
                ps.executeUpdate()

                ps.setLong(1, 3L); ps.setString(2, "room"); ps.setString(3, "m1"); ps.setString(4, "message")
                ps.setLong(5, 100L); ps.setLong(6, 100L); ps.setString(7, "hi"); ps.setString(8, msgPayload)
                ps.executeUpdate()
            }
        }

        val s = Session()
        s.context.restore()
        assertIs<ChatNode.UserUpdated>(s.nodes().first())
        val restoredText = s.context.snapshot().text()
        assertContains(restoredText, "<user-profile uid=\"1\" name=\"Alice\"/>")
        assertContains(restoredText, "from-name=\"Alice\" to-name=\"Alicia\"/>")

        // 迁移后的 chat_users 可以正常落盘并恢复 tag / role。
        s.post(Message("m2", listOf(Text("tagged")), ChatUser("1", "Alicia", false, tag = "星标", role = "owner")))
        val again = Session()
        again.context.restore()
        assertEquals("星标", again.timeline.user("1")?.tag)
        assertEquals("owner", again.timeline.user("1")?.role)
    }

    //endregion
}
