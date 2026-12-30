package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.database.openDatabase
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

class AgentRunTest {
    @TempDir lateinit var dir: Path
    private val runs by lazy { AgentRunRepository(openDatabase(dir.resolve("test.db").toString())) }

    @Test
    fun `startup closes only runs left open and keeps their request identity`(): Unit = runBlocking {
        runs.begin("crashed", "c", "test-chat", Clock.System.now(), emptyList())
        assertEquals(1, runs.interruptPending())
        assertEquals(0, runs.interruptPending())
        val run = runs.latest("c").single()
        assertEquals("crashed", run.runId)
        assertEquals("INTERRUPTED", run.endReason)
    }
}
