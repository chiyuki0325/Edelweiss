package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

class BackgroundTaskManagerTest {

    //region 前台快速路径与基本终态分类

    @Test
    fun `completes within foregroundWait without touching store or activeTasks`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "echo hi",
                foregroundWait = 2.seconds,
                outputMaxBytes = 4096,
            ) {
                ToolOutcome.text("hi")
            }

            val completed = assertIs<RunOrBackgroundResult.Completed>(result)
            assertEquals("hi", completed.outcome.singleText())
            assertEquals(0, store.recordStartedCount.get())
            assertEquals(0, store.recordFinishedCount.get())
            assertFalse(manager.hasActiveTasks)
            assertTrue(manager.completedTimeline().isEmpty())
            assertNull(completions.tryReceive().getOrNull())
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `foreground exception returns error outcome without touching store`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "boom",
                foregroundWait = 2.seconds,
                outputMaxBytes = 4096,
            ) {
                error("boom foreground")
            }

            val completed = assertIs<RunOrBackgroundResult.Completed>(result)
            assertTrue(completed.outcome.isError)
            assertTrue(completed.outcome.singleText().contains("boom foreground"))
            assertEquals(0, store.recordStartedCount.get())
            assertEquals(0, store.recordFinishedCount.get())
            assertFalse(manager.hasActiveTasks)
        } finally {
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `background exception records FAILED status with error summary`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        val allowFail = CompletableDeferred<Unit>()
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "fail later",
                foregroundWait = 20.milliseconds,
                outputMaxBytes = 4096,
            ) {
                allowFail.await()
                error("boom background")
            }

            val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(result)
            assertTrue(manager.hasActiveTasks)

            allowFail.complete(Unit)
            val record = withTimeout(2.seconds) { completions.receive() }

            assertEquals(backgrounded.taskId, record.id)
            assertEquals(BackgroundTaskStatus.FAILED, record.status)
            assertTrue(record.finalSummary.orEmpty().contains("boom background"))
            assertFalse(manager.hasActiveTasks)
            assertEquals(listOf(record), manager.completedTimeline())
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `killTask terminates running background task and records KILLED with live summary`(): Unit = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        val cleanedUp = CompletableDeferred<Unit>()
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "long sleep",
                foregroundWait = 20.milliseconds,
                outputMaxBytes = 4096,
            ) {
                currentCoroutineContext()[ToolTaskProgress]?.let { progress ->
                    progress.setOutputPath { "/tmp/bash-test.txt" }
                    progress.setLiveSummary { "Command: `sleep 60`" }
                }
                try {
                    awaitCancellation()
                } finally {
                    cleanedUp.complete(Unit)
                }
            }

            val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(result)
            assertEquals("/tmp/bash-test.txt", backgrounded.outputPath)
            assertEquals("Command: `sleep 60`", backgrounded.liveSummary)

            val killResult = manager.killTask(backgrounded.taskId)
            assertEquals(KillTaskResult.Killed(backgrounded.taskId), killResult)

            withTimeout(2.seconds) { cleanedUp.await() }
            val record = withTimeout(2.seconds) { completions.receive() }

            assertEquals(backgrounded.taskId, record.id)
            assertEquals(BackgroundTaskStatus.KILLED, record.status)
            assertTrue(record.finalSummary.orEmpty().contains("Killed by kill_task."))
            assertTrue(record.finalSummary.orEmpty().contains("Command: `sleep 60`"))
            assertEquals("/tmp/bash-test.txt", record.outputPath)
            assertFalse(manager.hasActiveTasks)
            assertIs<KillTaskResult.NotFound>(manager.killTask(backgrounded.taskId))
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    //endregion

    //region 升级窗口竞态

    @Test
    fun `tool finishing during recordStarted still completes background finalization`() = runBlocking {
        val enteredRecordStarted = CompletableDeferred<Unit>()
        val allowRecordStartedFinish = CompletableDeferred<Unit>()
        val allowToolFinish = CompletableDeferred<Unit>()
        val toolReturned = CompletableDeferred<Unit>()

        val store = HookedBackgroundTaskStore(
            onRecordStarted = {
                enteredRecordStarted.complete(Unit)
                allowRecordStartedFinish.await()
            },
        )
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        try {
            val call = async {
                manager.runOrBackground(
                    toolName = "bash",
                    intention = "race at promotion",
                    foregroundWait = 20.milliseconds,
                    outputMaxBytes = 4096,
                ) {
                    allowToolFinish.await()
                    toolReturned.complete(Unit)
                    ToolOutcome.text("finished during promotion")
                }
            }

            // 把调用方冻在 recordStarted 里，此时放行工具让它在升级过程中结束
            withTimeout(2.seconds) { enteredRecordStarted.await() }
            allowToolFinish.complete(Unit)
            withTimeout(2.seconds) { toolReturned.await() }
            // 给工具协程一点机会跑到交接判定处，再放行 recordStarted
            delay(20.milliseconds)
            allowRecordStartedFinish.complete(Unit)

            val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(withTimeout(2.seconds) { call.await() })
            val record = withTimeout(2.seconds) { completions.receive() }

            assertEquals(backgrounded.taskId, record.id)
            assertEquals(BackgroundTaskStatus.COMPLETED, record.status)
            assertEquals("finished during promotion", record.finalSummary)
            assertEquals(1, store.recordStartedCount.get())
            assertEquals(1, store.recordFinishedCount.get())
            assertFalse(manager.hasActiveTasks)
            assertEquals(listOf(record), manager.completedTimeline())
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `killTask racing with promotion after tool finishes still finalizes without leaking activeTasks`() = runBlocking {
        // 连续试跑多轮，用并发线程紧盯 activeTasks 注册窗口调用 killTask
        repeat(40) { round ->
            val enteredRecordStarted = CompletableDeferred<Unit>()
            val allowRecordStartedFinish = CompletableDeferred<Unit>()
            val allowToolFinish = CompletableDeferred<Unit>()
            val toolBodyFinished = CompletableDeferred<Unit>()
            val startKillRace = CompletableDeferred<Unit>()

            val store = HookedBackgroundTaskStore(
                onRecordStarted = {
                    enteredRecordStarted.complete(Unit)
                    allowRecordStartedFinish.await()
                },
            )
            val manager = BackgroundTaskManager(store)
            val (completions, collector) = collectCompletions(manager)
            val stopAttacker = CompletableDeferred<Unit>()
            val attacker = launch(Dispatchers.Default) {
                startKillRace.await()
                while (!stopAttacker.isCompleted) {
                    if (manager.killTask(1L) is KillTaskResult.Killed) break
                }
            }
            try {
                val call = async(Dispatchers.Default) {
                    manager.runOrBackground(
                        toolName = "bash",
                        intention = "race kill round $round",
                        foregroundWait = 5.milliseconds,
                        outputMaxBytes = 4096,
                    ) {
                        allowToolFinish.await()
                        toolBodyFinished.complete(Unit)
                        ToolOutcome.text("done-$round")
                    }
                }

                withTimeout(2.seconds) { enteredRecordStarted.await() }
                allowToolFinish.complete(Unit)
                withTimeout(2.seconds) { toolBodyFinished.await() }
                // 确保工具协程已经走到升级交接点，随后与 recordStarted 返回并发发起 killTask
                delay(5.milliseconds)
                startKillRace.complete(Unit)
                allowRecordStartedFinish.complete(Unit)

                val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(withTimeout(2.seconds) { call.await() })
                val record = withTimeout(2.seconds) { completions.receive() }

                assertEquals(backgrounded.taskId, record.id, "round $round")
                assertTrue(
                    record.status == BackgroundTaskStatus.COMPLETED || record.status == BackgroundTaskStatus.KILLED,
                    "round $round: unexpected status ${record.status}",
                )
                assertEquals(1, store.recordFinishedCount.get(), "round $round")
                assertFalse(manager.hasActiveTasks, "round $round leaked activeTasks")
            } finally {
                stopAttacker.complete(Unit)
                startKillRace.complete(Unit)
                attacker.cancel()
                collector.cancel()
                withContext(Dispatchers.IO) { manager.close() }
            }
        }
    }

    //endregion

    //region 调用方取消与升级失败

    @Test
    fun `cancelling caller during foregroundWait cancels tool without writing store`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val toolStarted = CompletableDeferred<Unit>()
        val toolCleanedUp = CompletableDeferred<Unit>()
        try {
            val caller = launch {
                manager.runOrBackground(
                    toolName = "bash",
                    intention = "cancelled foreground",
                    foregroundWait = 5.seconds,
                    outputMaxBytes = 4096,
                ) {
                    toolStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        toolCleanedUp.complete(Unit)
                    }
                }
            }

            withTimeout(2.seconds) { toolStarted.await() }
            caller.cancel(CancellationException("caller interrupted"))
            caller.join()

            withTimeout(2.seconds) { toolCleanedUp.await() }
            assertEquals(0, store.recordStartedCount.get())
            assertEquals(0, store.recordFinishedCount.get())
            assertFalse(manager.hasActiveTasks)
        } finally {
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `cancelling caller after promotion does not affect running background task`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        val allowFinish = CompletableDeferred<Unit>()
        try {
            val promotedId = CompletableDeferred<Long>()
            val callerScope = CoroutineScope(Job() + Dispatchers.Default)
            val callerJob = callerScope.launch {
                val result = manager.runOrBackground(
                    toolName = "bash",
                    intention = "survive caller cancel",
                    foregroundWait = 20.milliseconds,
                    outputMaxBytes = 4096,
                ) {
                    allowFinish.await()
                    ToolOutcome.text("still alive")
                }
                promotedId.complete(assertIs<RunOrBackgroundResult.Backgrounded>(result).taskId)
            }

            val taskId = withTimeout(2.seconds) { promotedId.await() }
            callerJob.join()
            callerScope.coroutineContext[Job]?.cancel()

            // 调用方作用域取消后，后台任务应继续运行并正常完成
            assertTrue(manager.hasActiveTasks)
            allowFinish.complete(Unit)

            val record = withTimeout(2.seconds) { completions.receive() }
            assertEquals(taskId, record.id)
            assertEquals(BackgroundTaskStatus.COMPLETED, record.status)
            assertEquals("still alive", record.finalSummary)
            assertFalse(manager.hasActiveTasks)
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `recordStarted failure cancels tool and leaves no active tasks`() = runBlocking {
        val toolCleanedUp = CompletableDeferred<Unit>()
        val store = HookedBackgroundTaskStore(
            onRecordStarted = { throw IllegalStateException("db unavailable") },
        )
        val manager = BackgroundTaskManager(store)
        try {
            val error = assertFailsWith<IllegalStateException> {
                manager.runOrBackground(
                    toolName = "bash",
                    intention = "db fail",
                    foregroundWait = 20.milliseconds,
                    outputMaxBytes = 4096,
                ) {
                    try {
                        awaitCancellation()
                    } finally {
                        toolCleanedUp.complete(Unit)
                    }
                }
            }

            assertEquals("db unavailable", error.message)
            withTimeout(2.seconds) { toolCleanedUp.await() }
            assertFalse(manager.hasActiveTasks)
            assertEquals(0, store.recordFinishedCount.get())
        } finally {
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `cancelling caller during recordStarted cancels tool and leaves no active tasks`() = runBlocking {
        val enteredRecordStarted = CompletableDeferred<Unit>()
        val toolCleanedUp = CompletableDeferred<Unit>()
        val store = HookedBackgroundTaskStore(
            onRecordStarted = {
                enteredRecordStarted.complete(Unit)
                awaitCancellation()
            },
        )
        val manager = BackgroundTaskManager(store)
        try {
            val caller = launch {
                manager.runOrBackground(
                    toolName = "bash",
                    intention = "cancel during promote",
                    foregroundWait = 20.milliseconds,
                    outputMaxBytes = 4096,
                ) {
                    try {
                        awaitCancellation()
                    } finally {
                        toolCleanedUp.complete(Unit)
                    }
                }
            }

            withTimeout(2.seconds) { enteredRecordStarted.await() }
            caller.cancel(CancellationException("cancelled during recordStarted"))
            caller.join()

            withTimeout(2.seconds) { toolCleanedUp.await() }
            assertFalse(manager.hasActiveTasks)
            assertEquals(0, store.recordFinishedCount.get())
        } finally {
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    //endregion

    //region close() 与各阶段的竞态

    @Test
    fun `close during foregroundWait fails fast without promoting dead task`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val toolStarted = CompletableDeferred<Unit>()
        val toolCleanedUp = CompletableDeferred<Unit>()

        val call = async(Dispatchers.Default) {
            manager.runOrBackground(
                toolName = "bash",
                intention = "close during foreground",
                foregroundWait = 5.seconds,
                outputMaxBytes = 4096,
            ) {
                toolStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    toolCleanedUp.complete(Unit)
                }
            }
        }

        withTimeout(2.seconds) { toolStarted.await() }
        withContext(Dispatchers.IO) { manager.close() }

        // 应立刻以 CancellationException 失败，绝不应白等满 5s 或升级死协程
        val error = withTimeout(1.seconds) {
            assertFailsWith<CancellationException> { call.await() }
        }
        assertFalse(error is TimeoutCancellationException, "runOrBackground hung instead of failing fast on close()")
        withTimeout(2.seconds) { toolCleanedUp.await() }
        assertEquals(0, store.recordStartedCount.get())
        assertEquals(0, store.recordFinishedCount.get())
        assertFalse(manager.hasActiveTasks)
    }

    @Test
    fun `close during recordStarted rejects promotion and leaves no active tasks`() = runBlocking {
        val enteredRecordStarted = CompletableDeferred<Unit>()
        val allowRecordStartedFinish = CompletableDeferred<Unit>()
        val toolCleanedUp = CompletableDeferred<Unit>()

        val store = HookedBackgroundTaskStore(
            onRecordStarted = {
                enteredRecordStarted.complete(Unit)
                allowRecordStartedFinish.await()
            },
        )
        val manager = BackgroundTaskManager(store)

        val call = async(Dispatchers.Default) {
            manager.runOrBackground(
                toolName = "bash",
                intention = "close during recordStarted",
                foregroundWait = 20.milliseconds,
                outputMaxBytes = 4096,
            ) {
                try {
                    awaitCancellation()
                } finally {
                    toolCleanedUp.complete(Unit)
                }
            }
        }

        withTimeout(2.seconds) { enteredRecordStarted.await() }
        withContext(Dispatchers.IO) { manager.close() }
        allowRecordStartedFinish.complete(Unit)

        val error = withTimeout(2.seconds) {
            assertFailsWith<CancellationException> { call.await() }
        }
        assertFalse(error is TimeoutCancellationException, "runOrBackground timed out during close()")
        withTimeout(2.seconds) { toolCleanedUp.await() }
        assertFalse(manager.hasActiveTasks)
        assertEquals(0, store.recordFinishedCount.get())
    }

    @Test
    fun `close during background execution drains tool cleanup without writing terminal status`() = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        var cleanedUp = false
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "drain on close",
                foregroundWait = 20.milliseconds,
                outputMaxBytes = 4096,
            ) {
                try {
                    awaitCancellation()
                } finally {
                    // 模拟 bash 杀进程树/回收句柄耗时，close() 应等它跑完再返回
                    Thread.sleep(60)
                    cleanedUp = true
                }
            }

            assertIs<RunOrBackgroundResult.Backgrounded>(result)
            assertTrue(manager.hasActiveTasks)

            withContext(Dispatchers.IO) { manager.close() }

            assertTrue(cleanedUp, "close() returned before tool finally block finished")
            assertFalse(manager.hasActiveTasks)
            assertEquals(0, store.recordFinishedCount.get())
            assertNull(completions.tryReceive().getOrNull())
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `runOrBackground rejects new calls after close`(): Unit = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        withContext(Dispatchers.IO) { manager.close() }

        val invoked = AtomicBoolean(false)
        assertFailsWith<IllegalStateException> {
            manager.runOrBackground(
                toolName = "bash",
                intention = "after close",
                foregroundWait = 1.seconds,
                outputMaxBytes = 4096,
            ) {
                invoked.set(true)
                ToolOutcome.text("should not run")
            }
        }
        assertFalse(invoked.get())
        assertEquals(0, store.recordStartedCount.get())
        assertFalse(manager.hasActiveTasks)
    }

    //endregion

    //region 并发任务、快照、落盘容错、游标与 killTaskTool

    @Test
    fun `concurrent promotions maintain sorted activeTasks snapshots with dynamic liveSummary and independent completion`(): Unit =
        runBlocking {
            val store = HookedBackgroundTaskStore()
            val manager = BackgroundTaskManager(store)
            val (completions, collector) = collectCompletions(manager)
            val allowFirstFinish = CompletableDeferred<Unit>()
            val allowSecondFinish = CompletableDeferred<Unit>()
            val summary1 = AtomicReference("phase-1")
            val summary2 = AtomicReference("step-a")
            try {
                // 模拟 READONLY 泳道同时发起两个慢工具并并发升级
                val firstCall = async(Dispatchers.Default) {
                    manager.runOrBackground(
                        toolName = "bash",
                        intention = "task A",
                        foregroundWait = 20.milliseconds,
                        outputMaxBytes = 4096,
                    ) {
                        currentCoroutineContext()[ToolTaskProgress]?.setLiveSummary { summary1.get() }
                        allowFirstFinish.await()
                        ToolOutcome.text("result A")
                    }
                }
                val secondCall = async(Dispatchers.Default) {
                    manager.runOrBackground(
                        toolName = "web_fetch",
                        intention = "task B",
                        foregroundWait = 20.milliseconds,
                        outputMaxBytes = 4096,
                    ) {
                        currentCoroutineContext()[ToolTaskProgress]?.setLiveSummary { summary2.get() }
                        allowSecondFinish.await()
                        ToolOutcome.text("result B")
                    }
                }

                val bgA = assertIs<RunOrBackgroundResult.Backgrounded>(withTimeout(2.seconds) { firstCall.await() })
                val bgB = assertIs<RunOrBackgroundResult.Backgrounded>(withTimeout(2.seconds) { secondCall.await() })
                assertNotEquals(bgA.taskId, bgB.taskId)

                val expectedOrder = listOf(bgA.taskId, bgB.taskId).sorted()
                val snapshot1 = manager.activeTasks()
                assertEquals(expectedOrder, snapshot1.map { it.id })
                assertEquals("phase-1", snapshot1.first { it.id == bgA.taskId }.liveSummary)
                assertEquals("step-a", snapshot1.first { it.id == bgB.taskId }.liveSummary)

                // liveSummary 必须在每次快照时实时求值，而不是冻结在升级瞬间
                summary1.set("phase-2")
                assertEquals("phase-2", manager.activeTasks().first { it.id == bgA.taskId }.liveSummary)

                // 先让 ID 更大的任务结束，验证另一任务不受影响且已结束任务立刻从 activeTasks 消失
                val higherId = expectedOrder.last()
                val lowerId = expectedOrder.first()
                if (higherId == bgA.taskId) allowFirstFinish.complete(Unit) else allowSecondFinish.complete(Unit)

                val firstDone = withTimeout(2.seconds) { completions.receive() }
                assertEquals(higherId, firstDone.id)
                assertEquals(BackgroundTaskStatus.COMPLETED, firstDone.status)
                assertEquals(listOf(lowerId), manager.activeTasks().map { it.id })

                // 再放行另一任务
                if (lowerId == bgA.taskId) allowFirstFinish.complete(Unit) else allowSecondFinish.complete(Unit)
                val secondDone = withTimeout(2.seconds) { completions.receive() }
                assertEquals(lowerId, secondDone.id)
                assertEquals(BackgroundTaskStatus.COMPLETED, secondDone.status)
                assertTrue(manager.activeTasks().isEmpty())
                assertFalse(manager.hasActiveTasks)
                assertEquals(setOf(bgA.taskId, bgB.taskId), manager.completedTimeline().map { it.id }.toSet())
            } finally {
                collector.cancel()
                withContext(Dispatchers.IO) { manager.close() }
            }
        }

    @Test
    fun `recordFinished failure still removes task from activeTasks without emitting completion`(): Unit = runBlocking {
        val recordFinishedAttempted = CompletableDeferred<Unit>()
        val store = HookedBackgroundTaskStore(
            onRecordFinished = {
                recordFinishedAttempted.complete(Unit)
                throw IllegalStateException("disk full")
            },
        )
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        val allowFinish = CompletableDeferred<Unit>()
        try {
            val result = manager.runOrBackground(
                toolName = "bash",
                intention = "fail persist",
                foregroundWait = 20.milliseconds,
                outputMaxBytes = 4096,
            ) {
                allowFinish.await()
                ToolOutcome.text("ok")
            }

            assertIs<RunOrBackgroundResult.Backgrounded>(result)
            assertTrue(manager.hasActiveTasks)

            allowFinish.complete(Unit)
            withTimeout(2.seconds) { recordFinishedAttempted.await() }
            // 等 catch 块清掉 activeTasks（落盘失败不会发完成事件，故轮询至退出活跃表）
            withTimeout(2.seconds) {
                while (manager.hasActiveTasks) {
                    delay(5.milliseconds)
                }
            }

            assertFalse(manager.hasActiveTasks)
            assertTrue(manager.activeTasks().isEmpty())
            assertTrue(manager.completedTimeline().isEmpty())
            assertNull(completions.tryReceive().getOrNull())
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `completedTimeline and advanceCursor respect composite (completedAt, id) order and monotonicity`(): Unit =
        runBlocking {
            val t0 = Instant.fromEpochMilliseconds(1_000L)
            val t1 = Instant.fromEpochMilliseconds(2_000L)
            val t2 = Instant.fromEpochMilliseconds(3_000L)
            val clock = MutableClock(t0)
            val store = HookedBackgroundTaskStore()
            val manager = BackgroundTaskManager(store = store, clock = clock)
            val (completions, collector) = collectCompletions(manager)
            val gates = List(3) { CompletableDeferred<Unit>() }
            try {
                // 依次升级 3 个任务，拿到固定顺序的 taskId: 1, 2, 3
                val ids = gates.mapIndexed { idx, gate ->
                    val res = manager.runOrBackground(
                        toolName = "bash",
                        intention = "task ${idx + 1}",
                        foregroundWait = 15.milliseconds,
                        outputMaxBytes = 4096,
                    ) {
                        gate.await()
                        ToolOutcome.text("out-${idx + 1}")
                    }
                    assertIs<RunOrBackgroundResult.Backgrounded>(res).taskId
                }
                assertEquals(listOf(1L, 2L, 3L), ids)

                // 任务 2 和任务 3 在同一毫秒 t1 完成，任务 1 最后在 t2 完成（启动序与完成序倒挂）
                clock.set(t1)
                gates[1].complete(Unit)
                withTimeout(2.seconds) { completions.receive() }
                gates[2].complete(Unit)
                withTimeout(2.seconds) { completions.receive() }

                clock.set(t2)
                gates[0].complete(Unit)
                withTimeout(2.seconds) { completions.receive() }

                assertEquals(listOf(2L, 3L, 1L), manager.completedTimeline().map { it.id })

                // 游标推进到 (t1, 2)：同毫秒内 id > 2 的任务 3 和后续任务 1 都必须保留
                manager.advanceCursor(cutoffCompletedAt = t1, cutoffTaskId = 2L)
                assertEquals(listOf(3L, 1L), manager.completedTimeline().map { it.id })

                // 传入更旧的游标不得回退
                manager.advanceCursor(cutoffCompletedAt = t1, cutoffTaskId = 1L)
                manager.advanceCursor(cutoffCompletedAt = t0, cutoffTaskId = 99L)
                assertEquals(listOf(3L, 1L), manager.completedTimeline().map { it.id })

                // 推进到最后一条之后时间线清空
                manager.advanceCursor(cutoffCompletedAt = t2, cutoffTaskId = 1L)
                assertTrue(manager.completedTimeline().isEmpty())
            } finally {
                collector.cancel()
                withContext(Dispatchers.IO) { manager.close() }
            }
        }

    @Test
    fun `killTaskTool validates task_id and returns expected json for killed and missing tasks`(): Unit = runBlocking {
        val store = HookedBackgroundTaskStore()
        val manager = BackgroundTaskManager(store)
        val (completions, collector) = collectCompletions(manager)
        try {
            val tool = manager.killTaskTool
            assertTrue(tool.validate(buildJsonObject { put("task_id", 0) }).isNotEmpty())
            assertTrue(tool.validate(buildJsonObject { put("task_id", -3) }).isNotEmpty())
            assertTrue(tool.validate(buildJsonObject { put("task_id", 1) }).isEmpty())

            val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(
                manager.runOrBackground(
                    toolName = "bash",
                    intention = "kill via tool",
                    foregroundWait = 20.milliseconds,
                    outputMaxBytes = 4096,
                ) {
                    awaitCancellation()
                },
            )

            val okOutcome = tool.execute(buildJsonObject { put("task_id", backgrounded.taskId) })
            assertFalse(okOutcome.isError)
            assertTrue(okOutcome.stillWorking)
            val payload = Json.parseToJsonElement(okOutcome.singleText()).jsonObject
            assertTrue(payload["ok"]!!.jsonPrimitive.boolean)
            assertEquals(backgrounded.taskId, payload["task_id"]!!.jsonPrimitive.long)

            val record = withTimeout(2.seconds) { completions.receive() }
            assertEquals(BackgroundTaskStatus.KILLED, record.status)

            val missingOutcome = tool.execute(buildJsonObject { put("task_id", 9999) })
            assertTrue(missingOutcome.isError)
            assertTrue(missingOutcome.stillWorking)
            assertTrue(missingOutcome.singleText().contains("9999"))
        } finally {
            collector.cancel()
            withContext(Dispatchers.IO) { manager.close() }
        }
    }

    @Test
    fun `internal CancellationException inside background block records INTERRUPTED and cleans up activeTasks`(): Unit =
        runBlocking {
            val store = HookedBackgroundTaskStore()
            val manager = BackgroundTaskManager(store)
            val (completions, collector) = collectCompletions(manager)
            val triggerInternalCancel = CompletableDeferred<Unit>()
            try {
                val backgrounded = assertIs<RunOrBackgroundResult.Backgrounded>(
                    manager.runOrBackground(
                        toolName = "web_fetch",
                        intention = "internal timeout",
                        foregroundWait = 20.milliseconds,
                        outputMaxBytes = 4096,
                    ) {
                        currentCoroutineContext()[ToolTaskProgress]?.setLiveSummary { "fetching..." }
                        triggerInternalCancel.await()
                        // 模拟工具自身内部 withTimeout 等抛出的 CancellationException（非 killTask / 非 close）
                        withTimeout(5.milliseconds) { awaitCancellation() }
                    },
                )

                triggerInternalCancel.complete(Unit)
                val record = withTimeout(2.seconds) { completions.receive() }

                assertEquals(backgrounded.taskId, record.id)
                assertEquals(BackgroundTaskStatus.INTERRUPTED, record.status)
                assertTrue(record.finalSummary.orEmpty().contains("Task interrupted."))
                assertTrue(record.finalSummary.orEmpty().contains("fetching..."))
                assertFalse(manager.hasActiveTasks)
                assertEquals(listOf(record), manager.completedTimeline())
            } finally {
                collector.cancel()
                withContext(Dispatchers.IO) { manager.close() }
            }
        }

    //endregion

    //region 测试辅助

    private class MutableClock(initial: Instant) : Clock {
        private val current = AtomicReference(initial)
        override fun now(): Instant = current.get()
        fun set(instant: Instant) {
            current.set(instant)
        }
    }

    private class HookedBackgroundTaskStore(
        private val delegate: InMemoryBackgroundTaskStore = InMemoryBackgroundTaskStore("agent-test"),
        private val onRecordStarted: suspend () -> Unit = {},
        private val onRecordFinished: suspend () -> Unit = {},
    ) : BackgroundTaskStore by delegate {
        val recordStartedCount = AtomicInteger(0)
        val recordFinishedCount = AtomicInteger(0)

        override suspend fun recordStarted(
            toolName: String,
            intention: String?,
            startedAt: Instant,
        ): Long {
            recordStartedCount.incrementAndGet()
            onRecordStarted()
            return delegate.recordStarted(toolName, intention, startedAt)
        }

        override suspend fun recordFinished(
            taskId: Long,
            toolName: String,
            intention: String?,
            startedAt: Instant,
            status: BackgroundTaskStatus,
            completedAt: Instant,
            finalSummary: String,
            outputPath: String?,
        ): BackgroundTaskRecord {
            recordFinishedCount.incrementAndGet()
            onRecordFinished()
            return delegate.recordFinished(
                taskId = taskId,
                toolName = toolName,
                intention = intention,
                startedAt = startedAt,
                status = status,
                completedAt = completedAt,
                finalSummary = finalSummary,
                outputPath = outputPath,
            )
        }
    }

    private fun CoroutineScope.collectCompletions(
        manager: BackgroundTaskManager,
    ): Pair<Channel<BackgroundTaskRecord>, Job> {
        val channel = Channel<BackgroundTaskRecord>(Channel.UNLIMITED)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            manager.taskCompletions.collect { channel.send(it) }
        }
        return channel to job
    }

    private fun ToolOutcome.singleText(): String {
        val text = assertNotNull(content.singleOrNull() as? LlmInputContent.Text)
        return text.text
    }

    //endregion
}
