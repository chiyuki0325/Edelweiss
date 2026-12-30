package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class SessionDatabaseTest {
    @TempDir lateinit var dir: Path
    private val file get() = dir.resolve("history.db").toString()

    @Test
    fun `opening a legacy database leaves its version and tables untouched`() {
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE clock (last_seq INTEGER)")
                it.execute("PRAGMA user_version = 13")
            }
        }
        assertFailsWith<IllegalStateException> { openDatabase(file) }
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().use {
                assertEquals(13, it.executeQuery("PRAGMA user_version").use { rows -> rows.getInt(1) })
                val tables = it.executeQuery("SELECT group_concat(name) FROM sqlite_master WHERE type='table'")
                assertEquals("clock", tables.use { rows -> rows.getString(1) })
            }
        }
    }

    @Test
    fun `mail and events resume independently and only running tasks are interrupted`() = runBlocking {
        val now = Instant.fromEpochMilliseconds(42)
        val db = openDatabase(file)
        val mail = AgentMessageRepository(db)
        val task = mail.insertTask("owner", "work")
        val events = RuntimeEventRepository(db)
        val payload = RuntimeEventPayload.Raw("notice", "hello")
        val first = events.insert(task.to, payload, now)
        val message = mail.insert("owner", task.to, AgentMessageType.MESSAGE, "follow up")
        val last = events.insert(task.to, payload, now)
        val tasks = BackgroundTaskRepository(db)
        val done = tasks.insertRunning(task.to, "test", now)
        tasks.markFinished(done, BackgroundTaskStatus.COMPLETED, now, "ok", null)
        val pending = tasks.insertRunning(task.to, "test", now)

        val reopened = openDatabase(file)
        assertEquals(listOf(message), AgentMessageRepository(reopened).load(task.to, task.id))
        assertEquals(listOf(last), RuntimeEventRepository(reopened).loadAfter(task.to, first.id))
        val restored = BackgroundTaskRepository(reopened)
        assertEquals(1, restored.markRunningAsInterrupted(now, "restart"))
        assertEquals(0, restored.markRunningAsInterrupted(now, "restart"))
        assertEquals(
            mapOf(done to BackgroundTaskStatus.COMPLETED, pending to BackgroundTaskStatus.INTERRUPTED),
            restored.loadCompleted(task.to).associate { it.id to it.status },
        )
    }
}
