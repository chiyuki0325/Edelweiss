package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.onebot.persistence.OneBotInboxRepository
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.compaction.CompactionCheckpoint
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatForwardInfo
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatNodeMapping
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.MessageSnapshot
import ink.chyk.edelweiss.database.tables.ChatTimelineTable
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.io.TempDir

class V5PersistenceTest {
    @TempDir
    lateinit var tempDir: Path

    private fun dbPath(name: String = "test.db"): String = tempDir.resolve(name).toString()

    @Test
    fun `ColumnMapping round-trips all ChatNode variants with nanosecond precision and clears stale columns on update`(): Unit =
        runBlocking {
            val db = openDatabase(dbPath("roundtrip.db"))
            val repo = ChatEventRepository(db)

            val t1 = Instant.parse("2026-12-19T12:34:56.123456789Z")
            val t2 = Instant.parse("2026-12-19T12:35:00.987654321Z")
            val alice = ChatUser("u1", "Alice", isBot = false, username = "alice", tag = "大佬", role = "admin")
            val bob = ChatUser("u2", "Bob", isBot = true, username = null)
            val attachment = ChatAttachment(
                type = ChatAttachmentType.PHOTO,
                mimeType = "image/png",
                fileName = "a.png",
                mediaId = "sha256",
            )

            val nodes = listOf<ChatNode>(
                ChatNode.Message(
                    seq = 1L,
                    receivedAt = t1,
                    occurredAt = t2,
                    message = ChatEventPayload.Message(
                        messageId = "m1",
                        content = listOf(
                            ChatContent.Text("hello "),
                            ChatContent.Bold(listOf(ChatContent.Text("world"))),
                        ),
                        sender = alice,
                        attachments = listOf(attachment),
                        replyToMessageId = "m0",
                        replyQuoteText = "quote",
                        forwardInfo = ChatForwardInfo(sender = bob, forwardedAt = t1),
                        isMyself = true,
                        isSelfSent = true,
                        isAssociatedChannelPost = false,
                    ),
                    replyTarget = MessageSnapshot(bob, listOf(ChatContent.Text("prev"))),
                    deletedAt = null,
                ),
                ChatNode.Message(
                    seq = 2L,
                    receivedAt = t1,
                    occurredAt = t1,
                    message = ChatEventPayload.Message(
                        messageId = "m2",
                        content = listOf(ChatContent.Text("anon")),
                        sender = null,
                    ),
                    deletedAt = t2,
                ),
                ChatNode.MessageEdited(
                    seq = 3L,
                    receivedAt = t1,
                    occurredAt = t2,
                    messageId = "m1",
                    content = listOf(ChatContent.Text("edited")),
                    attachments = emptyList(),
                    sender = null,
                ),
                ChatNode.MessageDeleted(4L, t1, t2, "m1"),
                ChatNode.BlockedMessage(5L, t1, t2, "m-blocked"),
                ChatNode.Reaction(6L, t1, t2, ChatEventPayload.Reaction("m1", "👍", 1, bob)),
                ChatNode.Service(
                    seq = 7L,
                    receivedAt = t1,
                    occurredAt = t2,
                    service = ChatEventPayload.Service(ChatServiceAction.MessagePinned("m1"), alice),
                    pinnedMessage = MessageSnapshot(alice, listOf(ChatContent.Text("pinned"))),
                ),
                ChatNode.UserProfile(8L, t1, t2, alice, isMyself = false),
                ChatNode.UserUpdated(9L, t1, t2, bob, alice, isMyself = false),
            )

            repo.write {
                apply("chat:1", ChatMutation(appended = nodes), stableTitle = null)
            }

            // 验证实体列、ext 差集（不含已提取字段）以及嵌套空骨架 {}。
            transaction(db) {
                val m1Row = ChatTimelineTable.selectAll().where { ChatTimelineTable.seq eq 1L }.single()
                assertEquals("m1", m1Row[ChatTimelineTable.messageId])
                assertEquals("u1", m1Row[ChatTimelineTable.senderId])
                assertEquals("Alice", m1Row[ChatTimelineTable.senderName])
                assertEquals("alice", m1Row[ChatTimelineTable.senderUsername])
                assertEquals(false, m1Row[ChatTimelineTable.senderIsBot])
                assertEquals("m0", m1Row[ChatTimelineTable.replyToMessageId])
                assertEquals("hello world", m1Row[ChatTimelineTable.text])
                assertEquals(t1.toEpochNanos(), m1Row[ChatTimelineTable.receivedAtNs])
                val m1Ext = Json.parseToJsonElement(m1Row[ChatTimelineTable.ext]).jsonObject
                assertFalse("seq" in m1Ext)
                assertFalse("type" in m1Ext)
                val senderExt = m1Ext["message"]!!.jsonObject["sender"]!!.jsonObject
                assertFalse("id" in senderExt)
                assertEquals(JsonPrimitive("大佬"), senderExt["tag"])
                assertEquals(JsonPrimitive("admin"), senderExt["role"])

                // m2 无发送者，未读撤回后 text 为 NULL，ext 中 sender 为 null。
                val m2Row = ChatTimelineTable.selectAll().where { ChatTimelineTable.seq eq 2L }.single()
                assertNull(m2Row[ChatTimelineTable.senderId])
                assertNull(m2Row[ChatTimelineTable.text])
                assertEquals(JsonNull, Json.parseToJsonElement(m2Row[ChatTimelineTable.ext]).jsonObject["message"]!!.jsonObject["sender"])
            }

            // 全量读回严格相等（含纳秒精度、tag/role、attachments、deletedAt）。
            val loaded = repo.loadHistory("chat:1", cutoff = 0L)
            assertEquals(nodes, loaded.nodes)

            // seq=4 为 MessageDeleted，loadMessageAttachments 应返回 null；未撤回带附件消息应返回附件列表。
            assertNull(repo.loadMessageAttachments("chat:1", "m1"))
            val withAttachment = ChatNode.Message(
                seq = 10L,
                receivedAt = t1,
                occurredAt = t2,
                message = ChatEventPayload.Message("m10", listOf(ChatContent.Text("pic")), alice, listOf(attachment)),
            )
            repo.write { apply("chat:1", ChatMutation(appended = listOf(withAttachment)), stableTitle = null) }
            assertEquals(listOf(attachment), repo.loadMessageAttachments("chat:1", "m10"))
        }

    @Test
    fun `ColumnMapping clears stale nullable columns on UPDATE and rejects conflicting ext keys`() {
        val db = openDatabase(dbPath("update_conflict.db"))
        val t1 = Instant.parse("2026-12-19T12:00:00.000000123Z")
        val alice = ChatUser("u1", "Alice", isBot = false, username = "alice")
        val withSender = ChatNode.Message(
            seq = 10L,
            receivedAt = t1,
            occurredAt = t1,
            message = ChatEventPayload.Message("m10", listOf(ChatContent.Text("hi")), alice, replyToMessageId = "m9"),
        )
        val withoutSender = withSender.copy(
            message = withSender.message.copy(sender = null, replyToMessageId = null),
        )

        transaction(db) {
            ChatTimelineTable.insert {
                it[chatId] = "chat:1"
                ChatNodeMapping.write(withSender, it)
                it[text] = "hi"
            }
            ChatTimelineTable.update({ ChatTimelineTable.seq eq 10L }) {
                ChatNodeMapping.write(withoutSender, it)
            }
            val row = ChatTimelineTable.selectAll().where { ChatTimelineTable.seq eq 10L }.single()
            assertNull(row[ChatTimelineTable.senderId])
            assertNull(row[ChatTimelineTable.senderName])
            assertNull(row[ChatTimelineTable.senderUsername])
            assertNull(row[ChatTimelineTable.senderIsBot])
            assertNull(row[ChatTimelineTable.replyToMessageId])
            assertEquals(withoutSender, ChatNodeMapping.read(row))

            // 模拟损坏数据：ext 里再次出现已提取列 seq，解码必须直接报错。
            ChatTimelineTable.update({ ChatTimelineTable.seq eq 10L }) {
                it[ext] = """{"seq":999,"message":{"content":[],"attachments":[],"replyQuoteText":null,"forwardInfo":null,"isMyself":false,"isSelfSent":false,"isAssociatedChannelPost":false,"sender":null},"replyTarget":null,"deletedAt":null}"""
            }
            val corrupted = ChatTimelineTable.selectAll().where { ChatTimelineTable.seq eq 10L }.single()
            assertFailsWith<IllegalStateException> { ChatNodeMapping.read(corrupted) }
        }
    }

    @Test
    fun `v1 upgrade preserves history and nanosecond precision and drops legacy usage`(): Unit =
        runBlocking {
            val path = dbPath("v1_upgrade.db")
            val mediaCacheDir = tempDir.resolve("media-cache")
            val preciseInstant = Instant.parse("2026-12-19T08:00:00.123456789Z")
            val alice = ChatUser("u1", "Alice", isBot = false, username = "alice")
            val eventPayload = Json.encodeToString<ChatEventPayload>(
                ChatEventPayload.Message("m1", listOf(ChatContent.Text("hello v1")), alice, replyToMessageId = "m0"),
            )
            val entries = listOf(
                StepEntry.Assistant(
                    listOf(
                        LlmOutputContent.Text("first line"),
                        LlmOutputContent.ToolCall("c1", "bash", buildJsonObject { put("cmd", "ls") }),
                        LlmOutputContent.Text("second line"),
                    ),
                ),
                StepEntry.ToolResult("c1", listOf(LlmInputContent.Text("file.txt")), stillWorking = false),
            )
            val entriesJson = Json.encodeToString(ListSerializer(StepEntry.serializer()), entries)
            val tsMs = 1_797_667_200_123L
            val hourStartMs = 1_797_667_200_000L

            // 构造真实 v1 库（含 media_cache、chat_events(seq/text)、agent_steps、background_tasks 等）。
            DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
                db.createStatement().use { st ->
                    st.execute("CREATE TABLE clock(id INT NOT NULL PRIMARY KEY, last_seq BIGINT NOT NULL)")
                    st.execute("INSERT INTO clock VALUES(1, 10)")
                    st.execute("CREATE TABLE media_cache(sha256 TEXT PRIMARY KEY, bytes BLOB NOT NULL, last_accessed_at_ms BIGINT NOT NULL)")
                    st.execute("INSERT INTO media_cache VALUES('${"a".repeat(64)}', X'010203', $tsMs)")
                    st.execute("CREATE TABLE chat_modes(chat_id TEXT PRIMARY KEY, offline BOOLEAN DEFAULT 0 NOT NULL)")
                    st.execute("INSERT INTO chat_modes VALUES('telegram:1', 1)")
                    st.execute("CREATE TABLE chat_events(id INTEGER PRIMARY KEY AUTOINCREMENT, seq BIGINT NOT NULL, chat_id TEXT NOT NULL, message_id TEXT NULL, received_at_ms BIGINT NOT NULL, occurred_at_ms BIGINT NOT NULL, text TEXT NULL, payload TEXT NOT NULL)")
                    st.execute("CREATE INDEX chat_events_chat_id_seq ON chat_events(chat_id, seq)")
                    st.execute("CREATE TABLE agent_steps(id INTEGER PRIMARY KEY AUTOINCREMENT, seq BIGINT NOT NULL, agent_id TEXT NOT NULL, step_started_at_ms BIGINT NOT NULL, committed_at_ms BIGINT NULL, status TEXT NOT NULL, entries TEXT NOT NULL, input_tokens BIGINT NOT NULL, output_tokens BIGINT NOT NULL, model_name TEXT NOT NULL)")
                    st.execute("CREATE TABLE agent_messages(id INTEGER PRIMARY KEY AUTOINCREMENT, seq BIGINT NOT NULL, from_agent TEXT NOT NULL, to_agent TEXT NOT NULL, type TEXT NOT NULL, content TEXT NOT NULL, at_ms BIGINT NOT NULL)")
                    st.execute("CREATE TABLE background_tasks(id INTEGER PRIMARY KEY AUTOINCREMENT, completed_seq BIGINT NULL, agent_id TEXT NOT NULL, tool_name TEXT NOT NULL, intention TEXT NULL, status TEXT NOT NULL, started_at_ms BIGINT NOT NULL, completed_at_ms BIGINT NULL, final_summary TEXT NULL, output_path TEXT NULL)")
                    st.execute("CREATE TABLE agent_compactions(agent_id VARCHAR(128) PRIMARY KEY, cutoff_seq BIGINT NOT NULL, cursors_json TEXT NOT NULL, states_json TEXT NOT NULL, summary TEXT NOT NULL, updated_at_ms BIGINT NOT NULL)")
                    st.execute("CREATE TABLE onebot_inbox(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id TEXT NOT NULL, received_at_ms BIGINT NOT NULL, raw TEXT NOT NULL, retry_at_ms BIGINT DEFAULT 0 NOT NULL, failures INT DEFAULT 0 NOT NULL, last_error TEXT NULL)")
                    st.execute("CREATE TABLE media_descriptions(id TEXT NOT NULL, detail TEXT NOT NULL, alt_text TEXT NOT NULL, sticker_set_name TEXT NULL, updated_at_ms BIGINT NOT NULL, PRIMARY KEY(id, detail))")
                    st.execute("CREATE TABLE model_usage_hourly(chat_id TEXT NOT NULL, hour_start_ms BIGINT NOT NULL, model_key TEXT NOT NULL, calls BIGINT NOT NULL, input_tokens BIGINT NOT NULL, output_tokens BIGINT NOT NULL, cache_read_tokens BIGINT NOT NULL, cache_measured_input_tokens BIGINT NOT NULL, cache_measured_calls BIGINT NOT NULL, PRIMARY KEY(chat_id, hour_start_ms, model_key))")
                    st.execute("PRAGMA user_version = 1")
                }
                db.prepareStatement("INSERT INTO chat_events(id, seq, chat_id, message_id, received_at_ms, occurred_at_ms, text, payload) VALUES(42, 5, 'telegram:1', 'm1', ?, ?, 'hello v1', ?)").use { ps ->
                    ps.setLong(1, tsMs); ps.setLong(2, tsMs); ps.setString(3, eventPayload)
                    ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO agent_steps(id, seq, agent_id, step_started_at_ms, committed_at_ms, status, entries, input_tokens, output_tokens, model_name) VALUES(7, 6, 'chat:telegram:1', ?, ?, 'COMPLETED', ?, 100, 50, 'gpt')").use { ps ->
                    ps.setLong(1, tsMs); ps.setLong(2, tsMs + 500); ps.setString(3, entriesJson)
                    ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO agent_messages(id, seq, from_agent, to_agent, type, content, at_ms) VALUES(3, 7, 'chat:telegram:1', 'sa-3', 'task', 'do work', ?)").use { ps ->
                    ps.setLong(1, tsMs); ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO background_tasks(id, completed_seq, agent_id, tool_name, intention, status, started_at_ms, completed_at_ms, final_summary, output_path) VALUES(9, 8, 'chat:telegram:1', 'bash', 'build', 'COMPLETED', ?, ?, 'ok', '/tmp/a')").use { ps ->
                    ps.setLong(1, tsMs); ps.setLong(2, tsMs + 1000); ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO agent_compactions VALUES('chat:telegram:1', 4, '{}', '{}', 'sum', ?)").use { ps ->
                    ps.setLong(1, tsMs); ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO onebot_inbox(id, chat_id, received_at_ms, raw, retry_at_ms, failures, last_error) VALUES(11, 'onebot:1', ?, '{}', ?, 1, 'err')").use { ps ->
                    ps.setLong(1, tsMs); ps.setLong(2, tsMs + 60_000); ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO media_descriptions VALUES('img_1', 'low', 'a cat', NULL, ?)").use { ps ->
                    ps.setLong(1, tsMs); ps.executeUpdate()
                }
                db.prepareStatement("INSERT INTO model_usage_hourly VALUES('telegram:1', ?, 'default', 2, 10, 20, 5, 10, 1)").use { ps ->
                    ps.setLong(1, hourStartMs); ps.executeUpdate()
                }
            }

            // 升级到当前版本并验证各仓储读写正常。
            val db = openDatabase(path, mediaCacheDir)
            // 二次打开应幂等无异常。
            openDatabase(path, mediaCacheDir)

            val chatRepo = ChatEventRepository(db)
            val history = chatRepo.loadHistory("telegram:1", 0L)
            assertEquals(1, history.nodes.size)
            val msgNode = history.nodes.single() as ChatNode.Message
            assertEquals("m1", msgNode.message.messageId)
            assertEquals("u1", msgNode.message.sender?.id)
            assertEquals("m0", msgNode.message.replyToMessageId)
            assertEquals(Instant.fromEpochMilliseconds(tsMs), msgNode.occurredAt)

            val stepRepo = AgentStepRepository(db)
            val steps = stepRepo.load("chat:telegram:1")
            assertEquals(1, steps.size)
            assertEquals(entries, steps.single().entries)
            assertEquals(Instant.fromEpochMilliseconds(tsMs), steps.single().stepStartedAt)
            assertEquals(Instant.fromEpochMilliseconds(tsMs + 500), steps.single().committedAt)

            // 验证 agent_steps.text 回填以及各表版本号/索引。
            DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
                val tables = conn.userTableNames()
                assertTrue("model_requests" in tables)
                assertTrue("model_usage_hourly" !in tables)
                conn.createStatement().executeQuery("PRAGMA user_version").use {
                    assertTrue(it.next())
                    assertEquals(SchemaMigrator.SCHEMA_VERSION, it.getInt(1))
                }
                conn.createStatement().executeQuery("SELECT text FROM agent_steps WHERE id = 7").use {
                    assertTrue(it.next())
                    assertEquals("first line\nsecond line", it.getString(1))
                }
                conn.createStatement().executeQuery("SELECT seq FROM sqlite_sequence WHERE name = 'chat_events'").use {
                    assertTrue(it.next())
                    assertTrue(it.getLong(1) >= 42L)
                }
                conn.createStatement().executeQuery("SELECT sender_id, reply_to_message_id, text FROM chat_timeline WHERE seq = 5").use {
                    assertTrue(it.next())
                    assertEquals("u1", it.getString(1))
                    assertEquals("m0", it.getString(2))
                    assertEquals("hello v1", it.getString(3))
                }
                val idxNames = buildSet {
                    conn.createStatement().executeQuery("PRAGMA index_list('chat_timeline')").use {
                        while (it.next()) add(it.getString("name"))
                    }
                }
                assertTrue("chat_timeline_chat_id_seq" in idxNames)
                assertTrue("chat_timeline_chat_id_message_id_seq" in idxNames)
                assertTrue("chat_timeline_chat_id_sender_id_seq" in idxNames)
                assertTrue("chat_timeline_chat_id_occurred_at_ns_seq" in idxNames)
                assertTrue("chat_timeline_chat_id_reply_to_message_id_seq" in idxNames)
            }

            val msgRepo = AgentMessageRepository(db)
            assertEquals(Instant.fromEpochMilliseconds(tsMs), msgRepo.load("sa-3", after = 0L).single().at)

            val taskRepo = BackgroundTaskRepository(db)
            val task = taskRepo.loadCompletedAfter("chat:telegram:1").single()
            assertEquals(Instant.fromEpochMilliseconds(tsMs), task.startedAt)
            assertEquals(Instant.fromEpochMilliseconds(tsMs + 1000), task.completedAt)
            assertEquals(BackgroundTaskStatus.COMPLETED, task.status)
            assertNull(task.metadata["original_motivation"])
            assertEquals("build", task.metadata.getValue("intention").jsonPrimitive.content)

            val compaction = AgentCompactionRepository(db).load("chat:telegram:1")
            assertNotNull(compaction)
            assertEquals(Instant.fromEpochMilliseconds(tsMs), compaction.updatedAt)

            val inboxItem = OneBotInboxRepository(db).head("onebot:1")
            assertNotNull(inboxItem)
            assertEquals(Instant.fromEpochMilliseconds(tsMs), inboxItem.receivedAt)
            assertEquals((tsMs + 60_000) * NANOS_PER_MILLI, inboxItem.retryAtNs)

            val mediaDesc = MediaDescriptionRepository(db).get("img_1")
            assertNotNull(mediaDesc)
            assertEquals(tsMs * NANOS_PER_MILLI, mediaDesc.updatedAtNs)

            // 确认新写入保留完整纳秒精度（不止毫秒）。
            val newStepId = stepRepo.insertPending(
                AgentStep(
                    seq = 20L,
                    agentId = "chat:telegram:1",
                    stepStartedAt = preciseInstant,
                    status = StepStatus.PENDING,
                    entries = entries,
                    modelName = "gpt",
                ),
            )
            assertTrue(newStepId > 7L)
            assertEquals(preciseInstant, stepRepo.load("chat:telegram:1", after = 10L).single().stepStartedAt)
            val newMsg = msgRepo.insert("a", "b", AgentMessageType.MESSAGE, "ping")
            assertNotNull(newMsg.at)
            AgentCompactionRepository(db).save(CompactionCheckpoint("chat:telegram:1", 20L, "s2", preciseInstant))
            assertEquals(preciseInstant, AgentCompactionRepository(db).load("chat:telegram:1")?.updatedAt)
        }
}
