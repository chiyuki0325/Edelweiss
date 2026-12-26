package ink.chyk.edelweiss.history

import ink.chyk.edelweiss.agent.GatedLlm
import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.newTestAgent
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.agent.tool.ToolPreparation
import ink.chyk.edelweiss.chat.ChatWorkTool
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.config.ModelApiFormat
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.nio.file.Path
import java.sql.SQLException
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

class HistoryQueryTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `history queries carry both motivations and stay in the foreground`() {
        newTestAgent("chat:1", GatedLlm()).use { agent ->
            val tool = queryHistoryTool(agent, tempDir.resolve("history.db"), "1", emptyList(), ZoneId.of("UTC"))
            assertFalse(tool.backgroundable)
            val required = tool.parameters.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            assertTrue("original_motivation" in required && "intention" in required)
            assertFalse("task_basis" in required)
            val chatTool = ChatWorkTool(tool)
            val args = buildJsonObject {
                put("original_motivation", "Find the request")
                put("intention", "Look up recent messages")
                put("sql", "SELECT 1")
            }
            assertIs<ToolPreparation.Rejected>(chatTool.prepare(args))
            val ready = assertIs<ToolPreparation.Ready>(chatTool.prepare(buildJsonObject {
                args.forEach { (key, value) -> put(key, value) }
                put("task_basis", "assigned")
            }))
            assertEquals(buildJsonObject { put("sql", "SELECT 1") }, ready.arguments)
            assertEquals("assigned", ready.metadata.getValue("task_basis").jsonPrimitive.content)
        }
    }

    @Test
    fun `main chat query environment exposes chat and own history with authorizer restrictions`(): Unit = runBlocking {
        val path = tempDir.resolve("history.db")
        val db = openDatabase(path.toString())
        val time = Instant.parse("2026-12-19T12:00:00.123456789Z")
        val alice = ChatUser("u1", "Alice", isBot = false)
        val blocked = ChatUser("blocked", "Blocked", isBot = false)

        val chatRepo = ChatEventRepository(db)
        chatRepo.write {
            apply(
                "chat:1",
                ChatMutation(
                    appended = listOf(
                        ChatNode.Message(
                            seq = 1L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m1",
                                content = listOf(ChatContent.Text("搜索设计")),
                                sender = alice,
                            ),
                        ),
                        ChatNode.Message(
                            seq = 2L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m2",
                                content = listOf(ChatContent.Text("被屏蔽的消息")),
                                sender = blocked,
                            ),
                        ),
                        ChatNode.MessageEdited(
                            seq = 4L,
                            receivedAt = time,
                            occurredAt = time,
                            messageId = "m2",
                            content = listOf(ChatContent.Text("被屏蔽用户的编辑")),
                            attachments = emptyList(),
                            sender = null,
                        ),
                        ChatNode.Reaction(
                            seq = 5L,
                            receivedAt = time,
                            occurredAt = time,
                            reaction = ChatEventPayload.Reaction("m1", "👍", 1, sender = null),
                        ),
                    ),
                    user = alice,
                ),
                stableTitle = null,
            )
            apply(
                "chat:2",
                ChatMutation(
                    appended = listOf(
                        ChatNode.Message(
                            seq = 6L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m6",
                                content = listOf(ChatContent.Text("搜索设计")),
                                sender = alice,
                            ),
                        ),
                    ),
                ),
                stableTitle = null,
            )
        }

        val stepRepo = AgentStepRepository(db)
        stepRepo.insertPending(
            AgentStep(
                seq = 3L,
                agentId = "chat:1",
                stepStartedAt = time,
                committedAt = time,
                status = StepStatus.COMPLETED,
                entries = listOf(
                    StepEntry.Assistant(
                        listOf(
                            LlmOutputContent.Reasoning(ModelApiFormat.CHAT_COMPLETIONS, "secret reasoning", "signature"),
                            LlmOutputContent.Text("我先搜索一下"),
                            LlmOutputContent.ToolCall("call-1", "bash", Json.parseToJsonElement("""{"command":"ls"}""")),
                        ),
                    ),
                    StepEntry.ToolResult(
                        "call-1",
                        listOf(
                            LlmInputContent.Text("result line 1"),
                            LlmInputContent.Text("result line 2"),
                            LlmInputContent.Image("data:image/png;base64,AAAA", ImageDetail.LOW),
                        ),
                        stillWorking = false,
                    ),
                ),
                modelName = "test-model",
            ),
        )
        AgentMessageRepository(db).insert("parent", "chat:1", AgentMessageType.MESSAGE, "hello from parent")
        val taskRepo = BackgroundTaskRepository(db)
        val taskId = taskRepo.insertRunning("chat:1", "bash", time, buildJsonObject {
            put("original_motivation", "check compatibility")
            put("intention", "build")
        })
        taskRepo.markFinished(taskId, BackgroundTaskStatus.COMPLETED, time, "done", "/tmp/out.txt")

        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = listOf("blocked"),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        try {
            val chat = environment.query("SELECT seq, kind, text FROM chat_timeline ORDER BY seq")
            assertEquals(listOf("seq", "kind", "text"), chat.columns)
            assertEquals(2, chat.rows.size)
            assertEquals("1", chat.rows[0][0].jsonPrimitive.content)
            assertEquals("message", chat.rows[0][1].jsonPrimitive.content)
            assertEquals("搜索设计", chat.rows[0][2].jsonPrimitive.content)
            assertEquals("5", chat.rows[1][0].jsonPrimitive.content)
            assertEquals("reaction", chat.rows[1][1].jsonPrimitive.content)

            val ext = environment.query(
                "SELECT json_extract(ext, '$.message.content[0].text') FROM chat_timeline WHERE seq = 1",
            )
            assertEquals("搜索设计", ext.rows.single().single().jsonPrimitive.content)

            val upper = environment.query("SELECT seq FROM CHAT_TIMELINE ORDER BY seq")
            assertEquals(listOf("1", "5"), upper.rows.map { it[0].jsonPrimitive.content })
            val cte = environment.query(
                "WITH recent AS (SELECT seq FROM chat_timeline) SELECT seq FROM recent ORDER BY seq",
            )
            assertEquals(listOf("1", "5"), cte.rows.map { it[0].jsonPrimitive.content })

            val users = environment.query("SELECT user_id, display_name FROM chat_users")
            assertEquals("u1", users.rows.single()[0].jsonPrimitive.content)
            assertEquals("Alice", users.rows.single()[1].jsonPrimitive.content)

            val search = environment.query("SELECT seq FROM search_chat('搜索')")
            assertEquals(listOf("1"), search.rows.map { it[0].jsonPrimitive.content })
            val both = environment.query(
                "SELECT seq FROM search_chat('搜索') INTERSECT SELECT seq FROM search_chat('设计')",
            )
            assertEquals(listOf("1"), both.rows.map { it[0].jsonPrimitive.content })

            val steps = environment.query("SELECT seq, text, tool_calls FROM agent_steps")
            assertEquals(1, steps.rows.size)
            val toolCalls = Json.parseToJsonElement(steps.rows[0][2].jsonPrimitive.content).jsonArray
            assertEquals(1, toolCalls.size)
            val tool = toolCalls[0].jsonObject
            assertEquals("call-1", tool["call_id"]!!.jsonPrimitive.content)
            assertEquals("bash", tool["name"]!!.jsonPrimitive.content)
            assertEquals("result line 1\nresult line 2", tool["result"]!!.jsonPrimitive.content)
            assertEquals("1", tool["image_count"]!!.jsonPrimitive.content)
            assertFalse("secret reasoning" in tool.toString())
            assertFalse("signature" in tool.toString())
            assertFalse("data:image" in tool.toString())

            val messages = environment.query("SELECT content FROM agent_messages")
            assertEquals("hello from parent", messages.rows.single().single().jsonPrimitive.content)

            val tasks = environment.query("SELECT tool_name, status, original_motivation, intention FROM background_tasks")
            assertEquals("bash", tasks.rows.single()[0].jsonPrimitive.content)
            assertEquals("COMPLETED", tasks.rows.single()[1].jsonPrimitive.content)
            assertEquals("check compatibility", tasks.rows.single()[2].jsonPrimitive.content)
            assertEquals("build", tasks.rows.single()[3].jsonPrimitive.content)

            assertDenied(environment, "SELECT * FROM main.chat_timeline")
            assertDenied(environment, "SELECT * FROM main.chat_timeline_fts")
            assertDenied(environment, "SELECT * FROM sqlite_master")
            assertDenied(environment, "SELECT * FROM sqlite_temp_master")
            assertDenied(environment, "PRAGMA user_version")
            assertDenied(environment, "ATTACH DATABASE ':memory:' AS x")
            assertDenied(environment, "SELECT load_extension('x')")
            assertDenied(environment, "SELECT SQLITE_VERSION()")
            assertDenied(environment, "SELECT SQLITE_COMPILEOPTION_GET(0)")
            assertDenied(environment, "WITH chat_timeline AS (SELECT * FROM main.chat_timeline) SELECT * FROM chat_timeline")
        } finally {
            environment.close()
        }
    }

    @Test
    fun `query results render as tsv with escapes and row limit marker`(): Unit = runBlocking {
        val path = tempDir.resolve("tsv.db")
        val db = openDatabase(path.toString())
        val time = Instant.parse("2026-12-19T12:00:00Z")
        ChatEventRepository(db).write {
            apply(
                "chat:1",
                ChatMutation(
                    appended = listOf(
                        ChatNode.Message(
                            seq = 1L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m1",
                                content = listOf(ChatContent.Text("第一条")),
                                sender = ChatUser("u1", "Alice", isBot = false),
                            ),
                        ),
                        ChatNode.Message(
                            seq = 2L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m2",
                                content = listOf(ChatContent.Text("第二条")),
                                sender = ChatUser("u1", "Alice", isBot = false),
                            ),
                        ),
                    ),
                ),
                stableTitle = null,
            )
        }
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
            maxRows = 1,
        )
        try {
            val limited = environment.query("SELECT seq, text FROM chat_timeline ORDER BY seq")
            assertTrue(limited.truncated)
            assertEquals(
                "seq\ttext\n1\t第一条\n# truncated: 1 rows returned\n",
                limited.toTsv(),
            )
            val escaped = environment.query(
                "SELECT NULL AS n, 'a' || char(9) || 'b' || char(10) || 'c' || char(13) || 'd' || char(92) || 'e' AS v",
            ).toTsv()
            assertEquals("n\tv\n\\N\ta\\tb\\nc\\rd\\\\e\n", escaped)
        } finally {
            environment.close()
        }
    }

    @Test
    fun `inner view names are rejected and scrubbed from errors`(): Unit = runBlocking {
        val path = tempDir.resolve("inner_name.db")
        val db = openDatabase(path.toString())
        val time = Instant.parse("2026-12-19T12:00:00.123456789Z")
        ChatEventRepository(db).write {
            apply(
                "chat:1",
                ChatMutation(
                    appended = listOf(
                        ChatNode.Message(
                            seq = 1L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m1",
                                content = listOf(ChatContent.Text("搜索")),
                                sender = ChatUser("u1", "Alice", isBot = false),
                            ),
                        ),
                    ),
                ),
                stableTitle = null,
            )
        }
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        try {
            environment.query("SELECT * FROM chat_timeline")
            val field = HistoryQueryEnvironment::class.java.getDeclaredField("innerViewToOuter")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val mappings = field.get(environment) as Map<String, String>
            val inner = mappings.keys.first()

            val error = runCatching {
                environment.query("WITH \"$inner\" AS (SELECT * FROM main.chat_timeline) SELECT * FROM \"$inner\"")
            }.exceptionOrNull()
            assertTrue(error is SQLException)
            assertFalse(inner in (error.message ?: ""))

            val sanitize = HistoryQueryEnvironment::class.java.getDeclaredMethod("sanitizeError", String::class.java)
            sanitize.isAccessible = true
            val scrubbed = sanitize.invoke(
                environment,
                "access to temp.$inner.seq is prohibited",
            ) as String
            assertFalse(inner in scrubbed)
            assertTrue(mappings.getValue(inner) in scrubbed)
        } finally {
            environment.close()
        }
    }

    @Test
    fun `subagent query environment only sees its own history`(): Unit = runBlocking {
        val path = tempDir.resolve("subagent.db")
        val db = openDatabase(path.toString())
        val time = Instant.parse("2026-12-19T12:00:00.123456789Z")
        val chatRepo = ChatEventRepository(db)
        chatRepo.write {
            apply(
                "chat:1",
                ChatMutation(
                    appended = listOf(
                        ChatNode.Message(
                            seq = 1L,
                            receivedAt = time,
                            occurredAt = time,
                            message = ChatEventPayload.Message(
                                messageId = "m1",
                                content = listOf(ChatContent.Text("聊天内容")),
                                sender = ChatUser("u1", "Alice", isBot = false),
                            ),
                        ),
                    ),
                ),
                stableTitle = null,
            )
        }
        AgentStepRepository(db).insertPending(
            AgentStep(
                seq = 2L,
                agentId = "sa-1",
                stepStartedAt = time,
                committedAt = time,
                status = StepStatus.COMPLETED,
                entries = listOf(StepEntry.Assistant(listOf(LlmOutputContent.Text("子代理记录")))),
                modelName = "test-model",
            ),
        )
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "sa-1",
            chatId = null,
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        try {
            assertEquals(
                listOf("2"),
                environment.query("SELECT seq FROM agent_steps").rows.map { it[0].jsonPrimitive.content },
            )
            assertTrue(runCatching { environment.query("SELECT * FROM chat_timeline") }.isFailure)
            assertTrue(runCatching { environment.query("SELECT * FROM search_chat('聊天')") }.isFailure)
        } finally {
            environment.close()
        }
    }

    @Test
    fun `recursive CTE is interrupted by the query timeout`(): Unit = runBlocking {
        val path = tempDir.resolve("timeout.db")
        openDatabase(path.toString())
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
            queryTimeout = 200.milliseconds,
        )
        try {
            val error = runCatching {
                environment.query(
                    "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt) SELECT count(*) FROM cnt",
                )
            }.exceptionOrNull()
            assertTrue(error is HistoryQueryTimeoutException, "Expected timeout, got $error")
        } finally {
            environment.close()
        }
    }

    @Test
    fun `cancellation interrupts a running query`(): Unit = runBlocking {
        val path = tempDir.resolve("cancel.db")
        openDatabase(path.toString())
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        try {
            val result = withTimeoutOrNull(200.milliseconds) {
                environment.query(
                    "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt) SELECT count(*) FROM cnt",
                )
            }
            assertNull(result)
        } finally {
            environment.close()
        }
    }

    @Test
    fun `multiple statements are rejected`(): Unit = runBlocking {
        val path = tempDir.resolve("multi.db")
        openDatabase(path.toString())
        val environment = HistoryQueryEnvironment(
            databasePath = path,
            agentId = "chat:1",
            chatId = "chat:1",
            blockedUserIds = emptyList(),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        try {
            val error = runCatching {
                environment.query("SELECT 1; SELECT * FROM main.chat_timeline")
            }.exceptionOrNull()
            assertTrue(error is SQLException, "Expected SQLException, got $error")
        } finally {
            environment.close()
        }
    }

    private suspend fun assertDenied(environment: HistoryQueryEnvironment, sql: String) {
        val error = runCatching { environment.query(sql) }.exceptionOrNull()
        assertTrue(error is SQLException, "Expected SQLException for [$sql], got $error")
    }
}
