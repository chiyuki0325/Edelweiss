package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.milliseconds

class AgentContextSnapshotBarrierTest {
    private class Entry(override val seq: Long) : TimelineEntry {
        override fun toMessages(): List<LlmMessage> =
            listOf(LlmMessage.User(listOf(LlmInputContent.Text("e$seq"))))
    }

    private class BarrierTimeline(private val events: MutableList<String>) : ExternalTimeline {
        private val mutex = Mutex()
        private val entries = ArrayList<TimelineEntry>()

        suspend fun write(seq: Long) = mutex.withLock {
            entries += Entry(seq)
            events += "write:$seq"
        }

        override suspend fun <T> withSnapshotBarrier(block: suspend () -> T): T = mutex.withLock {
            events += "enter"
            try {
                block()
            } finally {
                events += "exit"
            }
        }

        override suspend fun currentEntries(): List<TimelineEntry> {
            events += "read"
            return entries.toList()
        }
    }

    @Test
    fun `snapshot allocates seq and reads timeline inside its barrier`() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timeline = BarrierTimeline(events)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sequencer = Sequencer {
            events += "seq"
            entered.complete(Unit)
            release.await()
            10L
        }
        val context = AgentContext(
            agentId = "a",
            externalTimelines = listOf(timeline),
            journal = TemporaryStepJournal("a"),
            sequencer = sequencer,
            currentModelName = "m",
        )

        val snap = launch { context.snapshot() }
        entered.await()
        val writer = launch { timeline.write(5L) }
        delay(50.milliseconds)
        assertEquals(listOf("enter", "seq"), events.toList())
        release.complete(Unit)
        snap.join()
        writer.join()

        assertEquals(listOf("enter", "seq", "read", "exit", "write:5"), events.toList())
    }
}
