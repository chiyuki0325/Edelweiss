package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.compaction.CompactionCheckpoint
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.timeline.StepJournal
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.agent.timeline.mergeTimelines
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 各来源共用一把历史锁。持锁时取得不可变记录，释放锁之后才组装模型请求。 */
class AgentContext(
    val agentId: String,
    private val externalTimelines: List<Timeline>,
    private val journal: StepJournal,
    private val sequencer: Sequencer,
    private val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    private val leadingEntries: () -> List<TimelineEntry> = { emptyList() },
    private val trailingPrompt: suspend () -> String? = { null },
    private val trailingData: () -> String? = { null },
    private val compactionRepository: AgentCompactionRepository? = null,
    private val restoreSources: suspend (Long) -> Unit = {},
    private val persistState: (Long) -> Unit = {},
    private val progress: AgentProgressRepository? = null,
    private val trimStaleSteps: Boolean = false,
    private val currentModelName: String,
    private val clock: Clock = Clock.System,
    internal val renderWorkMetadata: WorkMetadataRenderer = { "" },
) {
    private val historyLock = Mutex()
    private var restored = false
    private var checkpoint: CompactionCheckpoint? = null

    @Volatile
    var readUpToSeq = 0L
        private set
    @Volatile
    var handledUpToSeq = 0L
        private set
    @Volatile
    private var lastCompletedStep: AgentStep? = null

    init {
        require(journal.agentId == agentId)
    }

    val lastCompletedStepId: Long? get() = lastCompletedStep?.id
    val hasUnfinishedToolLoop: Boolean
        get() = lastCompletedStep?.entries?.filterIsInstance<StepEntry.ToolResult>()?.any { it.stillWorking } == true

    //region 内存历史与持久化

    /** 等锁可以取消。进入后，提交数据库和应用到内存之间不能被取消。 */
    suspend fun <T> withHistoryLock(block: suspend () -> T): T = historyLock.withLock {
        withContext(NonCancellable) {
            if (!restored) {
                checkpoint = compactionRepository?.load(agentId)
                val cutoff = checkpoint?.cutoffSeq ?: 0L
                progress?.load(agentId)?.let {
                    readUpToSeq = it.readUpToSeq
                    handledUpToSeq = it.handledUpToSeq
                }
                journal.restore(cutoff)
                restoreSources(cutoff)
                lastCompletedStep = journal.entries().lastOrNull()
                restored = true
            }
            try {
                block()
            } catch (failure: Throwable) {
                // 若落盘后更新内存失败，下次读取前先恢复已提交的历史。
                restored = false
                throw failure
            }
        }
    }

    suspend fun restore(): CompactionCheckpoint? = withHistoryLock { checkpoint }

    internal suspend fun markHandled(through: Long) = withHistoryLock {
        require(through <= readUpToSeq)
        if (through > handledUpToSeq) {
            progress?.markHandled(agentId, through)
            handledUpToSeq = through
        }
    }

    internal suspend fun applyCompaction(next: CompactionCheckpoint) = withHistoryLock {
        require(next.agentId == agentId)
        require(next.cutoffSeq > (checkpoint?.cutoffSeq ?: 0L) && next.cutoffSeq <= readUpToSeq)
        requireNotNull(compactionRepository).save(next, persistState)
        externalTimelines.forEach { it.compact(next.cutoffSeq) }
        journal.compact(next.cutoffSeq)
        lastCompletedStep = journal.entries().lastOrNull()
        checkpoint = next
    }

    //endregion

    //region 快照

    data class Snapshot(
        val seq: Long,
        val startedAt: Instant,
        val system: String,
        val leading: List<TimelineEntry>,
        val checkpoint: CompactionCheckpoint?,
        val entries: List<TimelineEntry>,
        val trailingData: String?,
        val trailingPrompt: String?,
        val messages: List<LlmMessage>,
        val estimatedTokens: Long = 0,
    ) {
        val readUpToSeq get() = seq - 1
    }

    internal data class History(
        val checkpoint: CompactionCheckpoint?,
        val readUpToSeq: Long,
        val leading: List<TimelineEntry>,
        val entries: List<TimelineEntry>,
        val system: String,
    )

    private data class Captured(
        val checkpoint: CompactionCheckpoint?,
        val through: Long,
        val leading: List<TimelineEntry>,
        val external: List<List<TimelineEntry>>,
        val steps: List<AgentStep>,
        val startedAt: Instant,
    )

    private suspend fun capture(forStep: Boolean): Captured = withHistoryLock {
        val leading = leadingEntries()
        val external = externalTimelines.map { it.entries() }
        val steps = journal.entries()
        val now = clock.now()
        if (forStep) {
            val seq = progress?.reserveSnapshot(agentId) ?: sequencer.next()
            readUpToSeq = seq - 1
        }
        Captured(checkpoint, readUpToSeq, leading, external, steps, now)
    }

    private fun merge(data: Captured): List<TimelineEntry> =
        mergeTimelines(data.external + listOf(visibleSteps(data.steps)))

    internal suspend fun readForCompaction(): History {
        val data = capture(forStep = false)
        return History(data.checkpoint, data.through, data.leading, merge(data), systemPrompt)
    }

    suspend fun snapshot(): Snapshot {
        val data = capture(forStep = true)
        val entries = merge(data)
        val rendered = buildPrefix(data.leading, entries, data.checkpoint)
        val trailing = trailingPrompt()?.takeIf { it.isNotBlank() }
        val dataText = trailingData()?.takeIf { it.isNotBlank() }
        val messages = buildList {
            addAll(rendered)
            if (dataText != null) add(LlmMessage.User(listOf(LlmInputContent.Text(dataText))))
            if (trailing != null) add(LlmMessage.Developer(trailing))
        }
        return Snapshot(
            seq = data.through + 1,
            startedAt = data.startedAt,
            system = systemPrompt,
            leading = data.leading,
            checkpoint = data.checkpoint,
            entries = entries,
            trailingData = dataText,
            trailingPrompt = trailing,
            messages = messages,
            estimatedTokens = TokenEstimator.estimateContext(systemPrompt, messages),
        )
    }

    /**
     * journal 里真正进入上下文和压缩切片的 step。
     *
     * 先剥掉其他模型留下的 reasoning，再按 [trimStaleSteps] 决定要不要裁剪；开关关闭时结果就是只剥过 reasoning 的原始记录。
     */
    private fun visibleSteps(completed: List<AgentStep>): List<AgentStep> =
        stripForeignReasoning(completed)
            .let { if (trimStaleSteps) StepHistoryTrimmer.trim(it) else it }

    /**
     * 清掉其他模型留下的 reasoning，剥完变空的 assistant 条目一并丢掉。
     *
     * 移植自旧版 Edelweiss `composeContext` 里的 `stripReasoning`：reasoning 的签名只在本模型内有效，
     * 换模型后原样回放会带着对方模型的签名。[AgentStep.modelName] 记的是当时调用模型的 id。
     * 始终生效，不进配置：它清理的是请求内容本身，和 `trimStaleSteps` 那个省 token 的取舍无关。
     */
    private fun stripForeignReasoning(steps: List<AgentStep>): List<AgentStep> = steps.map { step ->
        if (step.modelName == currentModelName) return@map step
        step.copy(
            entries = step.entries.mapNotNull { entry ->
                if (entry !is StepEntry.Assistant) return@mapNotNull entry
                val content = entry.content.filterNot { it is LlmOutputContent.Reasoning }
                if (content.isEmpty()) null else StepEntry.Assistant(content)
            },
        )
    }

    internal fun buildPrefix(
        leading: List<TimelineEntry>,
        entries: List<TimelineEntry>,
        previous: CompactionCheckpoint?,
        trimmedOlderHistory: Boolean = false,
    ): List<LlmMessage> = render(buildList {
        addAll(leading)
        if (previous != null && previous.summary.isNotBlank()) {
            add(SummaryTimelineEntry(previous.cutoffSeq, previous.summary))
        }
        if (trimmedOlderHistory) add(TrimmedHistoryTimelineEntry(previous?.cutoffSeq ?: 0L))
        addAll(entries)
    })

    //endregion

    //region Step 日志

    internal suspend fun recentSteps() = withHistoryLock { journal.entries() + journal.pendingSteps() }

    /** 模型返回后、工具执行前，把 assistant 内容作为 PENDING step 落盘。 */
    suspend fun beginStep(
        snapshot: Snapshot,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep = withHistoryLock {
        journal.begin(
            seq = snapshot.seq,
            stepStartedAt = snapshot.startedAt,
            modelName = modelName,
            assistant = assistant,
            usage = usage,
        )
    }

    /** 工具执行完，补齐结果并把 step 标记为 COMPLETED。 */
    suspend fun completeStep(
        step: AgentStep,
        toolResults: List<StepEntry.ToolResult>,
    ): AgentStep = withHistoryLock {
        journal.complete(step, toolResults, clock.now()).also { lastCompletedStep = it }
    }

    /** 中断或放弃当前 step；已有记录会标成 ABORTED。 */
    suspend fun abortStep(step: AgentStep) = withHistoryLock {
        journal.abort(step, clock.now())
    }

    //endregion

    //region 模型消息

    /**
     * 把拉好的时间线渲染成模型消息。
     *
     * 连续的外部条目折叠成一条 user message。
     */
    private fun render(entries: List<TimelineEntry>): List<LlmMessage> {
        val messages = ArrayList<LlmMessage>()
        val userContent = ArrayList<LlmInputContent>()

        fun flushUser() {
            if (userContent.isEmpty()) return
            messages += LlmMessage.User(userContent.toList())
            userContent.clear()
        }

        for (entry in entries) {
            for (message in entry.toMessages(renderWorkMetadata)) {
                when (message) {
                    is LlmMessage.User -> userContent += message.content
                    else -> {
                        flushUser()
                        messages += message
                    }
                }
            }
        }
        flushUser()
        return messages
    }

    internal companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are Edelweiss, an assistant participating in a chat. " +
                    "Use the available tools when they are necessary."

        private const val TRIMMED_HISTORY_NOTICE =
            "<history-trimmed>Some earlier uncompacted history was omitted because it exceeded the context window.</history-trimmed>"

        fun estimateSummaryTokens(summary: String): Long =
            TokenEstimator.estimateEntry(SummaryTimelineEntry(0L, summary))

        fun trimmedHistoryNoticeTokens(): Long =
            TokenEstimator.estimateEntry(TrimmedHistoryTimelineEntry(0L))
    }

    private class SummaryTimelineEntry(
        override val seq: Long,
        private val summary: String,
    ) : TimelineEntry {
        override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOf(
            LlmMessage.User(
                listOf(LlmInputContent.Text("<conversation-summary>\n$summary\n</conversation-summary>")),
            ),
        )
    }

    private class TrimmedHistoryTimelineEntry(
        override val seq: Long,
    ) : TimelineEntry {
        override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOf(
            LlmMessage.Developer(TRIMMED_HISTORY_NOTICE),
        )
    }
    //endregion
}
