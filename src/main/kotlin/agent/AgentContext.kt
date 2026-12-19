package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 一个 AgentLoop 的上下文组装器。
 *
 * 它把两侧的时间线拉在一起：
 * - 外部世界：IM 消息（Renderer 产出的 RenderedContext）、本 Agent 的后台任务结果、子代理回信等。
 *   每个来源直接交出自己**最新**的时间线；来源可以有很多个，彼此没有主次。
 * - 内部世界：当前 AgentLoop 已经完成的 step journal。
 *
 * 拉链只认 [TimelineEntry]：外部时间线和 journal 都是 `List<TimelineEntry>`，归并算法不识别任何具体来源类型。
 * 渲染由 [TimelineEntry.toMessages] 完成。同一平台消息的重复投递、以及当前 loop 自己发送产生的回声，
 * 由产出 RenderedContextNode 的渲染/投影层按消息 ID 处理，AgentContext 不按具体类型分派。
 *
 * 每次 [snapshot] 先从全局时钟占一个序号，再读时间线，只取序号小于 [Snapshot.seq] 的条目。
 * 占号之后落盘的外部消息会拿到更大的序号，自然进入下一次 snapshot。
 *
 * 不引入「turn」概念：AgentLoop 只决定什么时候从 IDLE 进入运行态（REASONING / ACTING / AFTER_STEP）；
 * step 是模型调用边界，一次运行期间可以连续跑多个 step，每个 step 结束都可能看到新的外部消息。
 */
class AgentContext(
    val agentId: String,
    /**
     * 外部世界各自提供的时间线。
     *
     * 每次 snapshot 调用一次拿一次最新结果；实现方必须保证返回的列表按 [TimelineEntry.seq] 非降序，
     * 并且在交出之前已经完成自身去重和回声过滤。
     */
    private val externalTimelines: List<ExternalTimeline>,
    private val journal: StepJournal,
    /** 所有外部时间线和本 agent 的 step 共用的序号来源。 */
    private val sequencer: Sequencer,
    private val systemPromptProvider: suspend () -> String = { DEFAULT_SYSTEM_PROMPT },
    private val trailingPrompt: suspend () -> String? = { null },
    private val compactionRepository: AgentCompactionRepository? = null,
    /** 为 true 时，journal 交给上下文和压缩切片的 step 先经过 [StepHistoryTrimmer] 裁剪。 */
    private val trimStaleSteps: Boolean = false,
    /** 当前模型的 id（`llm.config.model`）；其他模型留下的 reasoning 不会回放给模型。 */
    private val currentModelName: String,
    private val clock: Clock = Clock.System,
) {
    /** step journal 的追加式压缩适配器；`advanceCursor` 在检查点恢复时推进内存游标。 */
    private val stepJournalTimeline = AppendOnlyTimeline(
        key = AGENT_STEPS_TIMELINE_KEY,
        read = {
            visibleSteps(journal.completedSteps()).map { CursorEntry(TimelineCursor.of(it.seq), it) }
        },
        advance = journal::advanceCursor,
    )

    /**
     * 参与压缩的时间线，顺序与 [snapshot] 的归并顺序一致：
     * 外部时间线在前，step journal 最后。
     */
    internal val compactableTimelines: List<CompactableTimeline> = buildList {
        addAll(externalTimelines.filterIsInstance<CompactableTimeline>())
        add(stepJournalTimeline)
    }

    init {
        require(journal.agentId == agentId) {
            "Journal belongs to ${journal.agentId}, expected $agentId"
        }
        require(compactableTimelines.map { it.key }.toSet().size == compactableTimelines.size) {
            "Compactable timeline keys must be unique: ${compactableTimelines.map { it.key }}"
        }
    }

    private val restoreMutex = Mutex()
    private val swapMutex = Mutex()
    private var restored = false
    private var checkpoint: CompactionCheckpoint? = null

    @Volatile
    private var lastCompletedStep: AgentStep? = null

    /** 最近一条已完成 step 的 ID（尚未加载或无已完成记录时为 null）。 */
    val lastCompletedStepId: Long? get() = lastCompletedStep?.id

    /** 最近一条已完成 step 是否仍有 `stillWorking = true` 的工具调用等待后续跟进。 */
    val hasUnfinishedToolLoop: Boolean
        get() = lastCompletedStep?.entries
            ?.filterIsInstance<StepEntry.ToolResult>()
            ?.any { it.stillWorking } == true

    /**
     * 一次 step 开始时的上下文快照。
     *
     * [seq] 会作为这次 step 的排序键，也是读取外部时间线的上界；[startedAt] 只用于审计。
     * [messages] 已经按序号把外部世界和 journal 拉在一起。
     * [estimatedTokens] 是这份快照交给模型时的输入体积估算，调用方据此判断模型窗口够不够。
     */
    data class Snapshot(
        val seq: Long,
        val startedAt: Instant,
        val system: String,
        val messages: List<LlmMessage>,
        val estimatedTokens: Long = 0,
        /** 本次快照在同步栅栏内各可标识外部时间线实际看到的最大序号（闭区间），按时间线 key 索引。 */
        val seenWatermarks: Map<String, Long> = emptyMap(),
    )

    /**
     * 组装当前上下文。
     *
     * 所有外部时间线的同步栅栏包住整个占号与读取过程：先在栅栏内占一个序号，再读时间线并过滤出
     * 序号小于它的条目。这样快照不会读到期时正在被写入或替换的投影；模型调用和工具执行期间落盘的消息
     * 序号更大，会排在这个 step 之后。
     *
     * 若存在已落盘的 [CompactionCheckpoint]，冷启动时先按其游标恢复各时间线，
     * 并把压缩摘要固定放在时间线最开头。
     *
     * 压缩在后台完成时 [applyCompaction] 会逐条推进时间线游标，和这里读时间线互斥：
     * 一次请求看到的要么是替换前的完整上下文，要么是替换后的，不会撞见「聊天已换到新游标、
     * journal 还在旧游标、摘要也还是旧的」这种中间状态。
     */
    suspend fun snapshot(): Snapshot = swapMutex.withLock {
        val activeCheckpoint = restore()
        withSnapshotBarriers(externalTimelines) {
            val snapshotSeq = sequencer.next()
            val startedAt = clock.now()
            val timelines = ArrayList<List<TimelineEntry>>(externalTimelines.size + 2)
            val seenWatermarks = LinkedHashMap<String, Long>(externalTimelines.size)
            for (timeline in externalTimelines) {
                timelines += timeline.currentEntries().filter { it.seq < snapshotSeq }
                if (timeline is CompactableTimeline) {
                    seenWatermarks[timeline.key] = timeline.visibleWatermark(snapshotSeq)
                }
            }
            val completedSteps = journal.completedSteps()
            lastCompletedStep = completedSteps.lastOrNull()
            timelines += visibleSteps(completedSteps)
            val merged = buildList {
                val summary = activeCheckpoint?.summary?.takeIf { it.isNotBlank() }
                if (summary != null) {
                    add(SummaryTimelineEntry(activeCheckpoint.cutoffSeq, summary))
                }
                addAll(mergeTimelines(timelines))
            }
            val rendered = render(merged)
            val trailing = trailingPrompt()?.takeIf { it.isNotBlank() }
            val messages = if (trailing != null) {
                // 独立追加在末尾，避免改写前一条 User 消息的序列化结构（单文本 vs 数组）从而破坏前缀 KV 缓存
                rendered + LlmMessage.User(listOf(LlmInputContent.Text(trailing)))
            } else {
                rendered
            }
            val system = systemPromptProvider()
            Snapshot(
                seq = snapshotSeq,
                startedAt = startedAt,
                system = system,
                messages = messages,
                estimatedTokens = TokenEstimator.estimateContext(system, messages),
                seenWatermarks = seenWatermarks,
            )
        }
    }

    /**
     * journal 里真正进入上下文和压缩切片的 step。
     *
     * 先剥掉其他模型留下的 reasoning，再按 [trimStaleSteps] 决定要不要裁剪；开关关闭时结果就是只剥过 reasoning 的原始记录。
     */
    private fun visibleSteps(completed: List<AgentStep>): List<AgentStep> =
        stripForeignReasoning(completed)
            .let { if (trimStaleSteps) StepHistoryTrimmer.trim(it) else it }

    private suspend fun <T> withSnapshotBarriers(
        timelines: List<ExternalTimeline>,
        index: Int = 0,
        block: suspend () -> T,
    ): T = if (index == timelines.size) {
        block()
    } else {
        timelines[index].withSnapshotBarrier { withSnapshotBarriers(timelines, index + 1, block) }
    }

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

    /**
     * 幂等的冷启动恢复。
     *
     * 先把检查点里的 `(cursor, state)` 分发给所有 [compactableTimelines]（外部时间线 + step journal），
     * 再让 journal 从已推进的游标之后加载。外层显式调用过时直接返回；
     * 未显式调用的持久化 agent 在首次 [snapshot] 时也走这里，自动完成懒恢复。
     */
    suspend fun restore(): CompactionCheckpoint? = restoreMutex.withLock {
        if (!restored) {
            val loaded = compactionRepository?.load(agentId)
            checkpoint = loaded
            // 从未压缩过（loaded == null）时也要分发 null，让 ChatEventTimeline 在无检查点冷启动时
            // 从头回放 chat_events 建好 Projector。
            for (timeline in compactableTimelines) {
                timeline.applyCheckpoint(
                    cursor = loaded?.cursors?.get(timeline.key),
                    state = loaded?.states?.get(timeline.key),
                )
            }
            journal.restore()
            lastCompletedStep = journal.completedSteps().lastOrNull()
            restored = true
        }
        checkpoint
    }

    /** 当前生效的检查点，纯内存读取，不触碰数据库。 */
    internal suspend fun currentCheckpoint(): CompactionCheckpoint? = restoreMutex.withLock { checkpoint }

    /** 系统提示词，供压缩请求保持与主对话的前缀一致。 */
    internal suspend fun systemPrompt(): String = systemPromptProvider()

    /**
     * 把各时间线切出的前缀按 [compactableTimelines] 的顺序归并、渲染成压缩请求的 messages。
     *
     * [entriesByTimeline] 必须与 [compactableTimelines] 一一对应；本次未切出条目的源传空列表。
     * 上一轮摘要固定置顶，与 [snapshot] 的组装方式一致；[trimmedOlderHistory] 为 true 时在摘要与
     * 保留段之间插一条简短的断层提示，说明更早的未压缩历史已因超窗跳过。
     */
    internal fun buildCompactionPrefix(
        entriesByTimeline: List<List<TimelineEntry>>,
        previous: CompactionCheckpoint?,
        trimmedOlderHistory: Boolean = false,
    ): List<LlmMessage> {
        val merged = buildList {
            val summary = previous?.summary?.takeIf { it.isNotBlank() }
            if (summary != null) {
                add(SummaryTimelineEntry(previous.cutoffSeq, summary))
            }
            if (trimmedOlderHistory) {
                add(TrimmedHistoryTimelineEntry(previous?.cutoffSeq ?: 0L))
            }
            addAll(mergeTimelines(entriesByTimeline))
        }
        return render(merged)
    }

    /**
     * 压缩检查点写盘后切到新游标与新摘要；正在执行的 step 不受影响，下一次 snapshot 自动生效。
     *
     * 只对 `(cursor, state)` 相对上一轮发生变化的源调 [CompactableTimeline.applyCheckpoint]，
     * 避免无谓重建未推进的源（例如本次只压了 step、聊天事件全在保留窗口）。
     *
     * 压缩在后台完成时这里会和正在进行的 [snapshot] 抢同一把锁；聊天投影的读库重放在锁内完成，
     * 之后还要等会话的串行队列换上，所以锁可能多持有几十毫秒。
     */
    suspend fun applyCompaction(checkpoint: CompactionCheckpoint) = swapMutex.withLock {
        require(checkpoint.agentId == agentId) {
            "Compaction belongs to ${checkpoint.agentId}, expected $agentId"
        }
        val previous = restoreMutex.withLock { this.checkpoint }
        for (timeline in compactableTimelines) {
            val cursor = checkpoint.cursors[timeline.key]
            val state = checkpoint.states[timeline.key]
            val unchanged = cursor == previous?.cursors?.get(timeline.key) &&
                state == previous?.states?.get(timeline.key)
            if (!unchanged) timeline.applyCheckpoint(cursor, state)
        }
        // 全部时间线推进成功后再切换内存检查点；中途失败时保持上一份，重试还能切到同一段历史。
        restoreMutex.withLock {
            this.checkpoint = checkpoint
            restored = true
        }
        lastCompletedStep = journal.completedSteps().lastOrNull()
    }

    /** 模型返回后、工具执行前，把 assistant 内容作为 PENDING step 落盘。 */
    suspend fun beginStep(
        snapshot: Snapshot,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep = journal.begin(
        seq = snapshot.seq,
        stepStartedAt = snapshot.startedAt,
        modelName = modelName,
        assistant = assistant,
        usage = usage,
    )

    /** 工具执行完，补齐结果并把 step 标记为 COMPLETED。 */
    suspend fun completeStep(
        step: AgentStep,
        toolResults: List<StepEntry.ToolResult>,
    ): AgentStep = journal.complete(step, toolResults, clock.now()).also { completed ->
        lastCompletedStep = completed
    }

    /** 中断或放弃当前 step；已有记录会标成 ABORTED。 */
    suspend fun abortStep(step: AgentStep) {
        journal.abort(step, clock.now())
    }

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
            for (message in entry.toMessages()) {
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
        override fun toMessages(): List<LlmMessage> = listOf(
            LlmMessage.User(
                listOf(LlmInputContent.Text("<conversation-summary>\n$summary\n</conversation-summary>")),
            ),
        )
    }

    private class TrimmedHistoryTimelineEntry(
        override val seq: Long,
    ) : TimelineEntry {
        override fun toMessages(): List<LlmMessage> = listOf(
            LlmMessage.User(listOf(LlmInputContent.Text(TRIMMED_HISTORY_NOTICE))),
        )
    }
}
