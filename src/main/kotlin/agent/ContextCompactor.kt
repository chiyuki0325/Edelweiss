package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.config.CompactionConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.database.repos.BackgroundTaskRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.renderer.Renderer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory

/** 一次上下文压缩所需的参数。 */
data class CompactionParams(
    val agentId: String,
    val chatId: String,
    val chatModel: String,
    val compactionConfig: CompactionConfig,
    val projectionEnabled: Boolean,
    val renderer: Renderer,
    val systemPrompt: suspend () -> String,
    val tools: List<AgentTool>,
)

/**
 * 聊天 agent 的异步上下文压缩协调器。
 *
 * 压缩不修改正在运行中的上下文数组：只对 `<= newCutoff` 的已冻结历史切片运行一次临时 [Agent]，
 * 产出摘要后原地覆写该 agent 在 `agent_compactions` 中的唯一检查点行，再交由调用方推进内存游标。
 * 压缩与失败重试期间由调用方负责临时阻断主聊天调度器，避免主聊天继续争抢同一提供商的并发/速率配额。
 *
 * TODO: 支持手动触发压缩（例如 `/compact` 命令），手动压缩应绕过 token 阈值直接执行。
 */
class ContextCompactor(
    private val agentRegistry: AgentRegistry,
    private val chatEventRepository: ChatEventRepository,
    private val stepRepository: AgentStepRepository,
    private val compactionRepository: AgentCompactionRepository,
    private val backgroundTaskRepository: BackgroundTaskRepository? = null,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryDelay: Duration = DEFAULT_RETRY_DELAY,
    private val clock: Clock = Clock.System,
) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(!retryDelay.isNegative()) { "retryDelay must not be negative" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val inProgress = ConcurrentHashMap.newKeySet<String>()

    /**
     * 计算当前上下文的有效输入 token 数。
     *
     * 优先采用模型返回的真实 `usage.inputTokens`；若提供商未返回（<= 0），回落到本地估算器。
     */
    fun effectiveContextTokens(
        reportedInputTokens: Long?,
        system: String?,
        messages: List<LlmMessage>,
    ): Long = reportedInputTokens?.takeIf { it > 0L }
        ?: TokenEstimator.estimateContext(system, messages)

    /**
     * 判断当前是否达到自动压缩的触发阈值（未在压缩中且有效总 token 超过 `maxContextTokens`）。
     *
     * 这是纯内存的第一阶段触发判断：未达上限时不查库；真正进入压缩后，
     * 再由 [selectCompactionSlice] 按 `workingWindowTokens` 决定能切出哪一段历史（无可切条目时跳过）。
     */
    fun shouldAutoCompact(
        agentId: String,
        reportedInputTokens: Long?,
        system: String?,
        messages: List<LlmMessage>,
        config: CompactionConfig,
    ): Boolean {
        if (agentId in inProgress) return false
        return effectiveContextTokens(reportedInputTokens, system, messages) > config.maxContextTokens
    }

    /**
     * 执行一次自动压缩。
     *
     * 按固定间隔最多重试 [maxAttempts] 次；全部失败或无需压缩时返回 null。
     */
    suspend fun compactIfNeeded(
        params: CompactionParams,
        reportedInputTokens: Long?,
        currentSystem: String?,
        currentMessages: List<LlmMessage>,
        onCommitted: suspend (CompactionCheckpoint) -> Unit = {},
    ): CompactionCheckpoint? {
        if (
            !shouldAutoCompact(
                agentId = params.agentId,
                reportedInputTokens = reportedInputTokens,
                system = currentSystem,
                messages = currentMessages,
                config = params.compactionConfig,
            )
        ) {
            return null
        }

        if (!inProgress.add(params.agentId)) return null
        return try {
            var lastError: Exception? = null
            for (attempt in 1..maxAttempts) {
                try {
                    val checkpoint = runCompaction(params)
                    if (checkpoint != null) {
                        compactionRepository.save(checkpoint)
                        onCommitted(checkpoint)
                        return checkpoint
                    }
                    logger.warn(
                        "Auto compaction produced empty or invalid output: agentId={} attempt={}/{}",
                        params.agentId, attempt, maxAttempts,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: NothingToCompactException) {
                    logger.debug("Skipping compaction for {}: {}", params.agentId, error.message)
                    return null
                } catch (error: Exception) {
                    lastError = error
                    logger.warn(
                        "Auto compaction failed: agentId={} attempt={}/{} error={}",
                        params.agentId, attempt, maxAttempts, error.message ?: error::class.simpleName,
                    )
                }
                if (attempt < maxAttempts && retryDelay > Duration.ZERO) {
                    delay(retryDelay)
                }
            }
            logger.error(
                "Auto compaction gave up after {} attempts: agentId={}",
                maxAttempts, params.agentId, lastError,
            )
            null
        } finally {
            inProgress.remove(params.agentId)
        }
    }

    private suspend fun runCompaction(params: CompactionParams): CompactionCheckpoint? {
        val previous = compactionRepository.load(params.agentId)
        val prevEventId = previous?.cutoffEventId ?: 0L
        val prevStepId = previous?.cutoffStepId ?: 0L
        val prevTaskCompletedAt = previous?.cutoffTaskCompletedAt
        val prevTaskId = previous?.cutoffTaskId ?: 0L

        val storedEvents = chatEventRepository.loadAfter(params.chatId, prevEventId)
        val completedSteps = stepRepository.load(params.agentId, prevStepId)
            .filter { it.status == StepStatus.COMPLETED }
        val completedTasks = backgroundTaskRepository
            ?.loadCompletedAfter(params.agentId, prevTaskCompletedAt, prevTaskId)
            .orEmpty()

        val slice = selectCompactionSlice(
            params = params,
            previous = previous,
            storedEvents = storedEvents,
            completedSteps = completedSteps,
            completedTasks = completedTasks,
        ) ?: throw NothingToCompactException("working window covers all current entries")

        // 只用被压缩的前缀事件跑一次临时投影，精确拿到 cutoffEventId 那一刻的 chatTitle、users 种子与渲染节点。
        val compactedProjector = newProjector(
            chatId = params.chatId,
            projectionEnabled = params.projectionEnabled,
            initialTitle = previous?.chatTitle,
            initialUsers = previous?.users.orEmpty(),
        )
        slice.compactedEvents.forEach { compactedProjector.accept(it.event) }
        val compactedSnapshot = compactedProjector.snapshot()
        val compactedRendered = params.renderer.render(compactedSnapshot).nodes

        val instructionText = PromptRenderer.render(COMPACTION_PROMPT_TEMPLATE)
        val timelineEntries = buildList<TimedEntry> {
            val prevSummary = previous?.summary?.takeIf { it.isNotBlank() }
            if (prevSummary != null) {
                add(StaticUserEntry(previous.cutoffAt, "<conversation-summary>\n$prevSummary\n</conversation-summary>"))
            }
            addAll(compactedRendered)
            addAll(slice.compactedTasks)
            addAll(slice.compactedSteps)
        }.sortedBy { it.at }

        val instructionAt = maxOf(
            clock.now(),
            timelineEntries.lastOrNull()?.at ?: slice.cutoffAt,
        )
        val fullTimeline = timelineEntries + StaticUserEntry(instructionAt, instructionText)

        // 当复用主聊天模型（compactionConfig.model 为 null 或等于主聊天模型）时，保持与主对话完全一致的 tools 定义、
        // systemPrompt 和前缀消息，使支持前缀 KV 缓存的模型能够命中缓存。
        // 更改 tools 列表会破坏前缀缓存（例如 Anthropic 的缓存前缀顺序为 tools -> system -> messages），
        // 该策略对所有支持前缀缓存的模型通用，不做提供商特定分支。
        // 传入的 tool 包装成无副作用桩，防止模型意外发起工具调用产生真实副作用。
        val modelName = params.compactionConfig.model ?: params.chatModel
        val reuseMainModel = modelName == params.chatModel
        val systemPromptProvider: suspend () -> String = if (reuseMainModel) {
            params.systemPrompt
        } else {
            { "You are a conversation context compressor." }
        }
        val compactionTools = if (reuseMainModel) {
            params.tools.map(::NoOpCompactionTool)
        } else {
            emptyList()
        }

        val compactionAgentId = "compact:${params.agentId}:${UUID.randomUUID()}"
        val agent = agentRegistry.getOrCreate(compactionAgentId) {
            AgentSpec(
                model = modelName,
                systemPrompt = systemPromptProvider,
                externalTimelines = listOf { fullTimeline },
                tools = compactionTools,
                maxSteps = 1,
                evictable = true,
                persistJournal = false,
            )
        }
        val assistant = try {
            agent.runAndAwait()
        } finally {
            agentRegistry.remove(compactionAgentId)
        } ?: return null

        // TODO(ToolChoice.FORCE): 复用主模型时必须保持 tool_choice 不变，否则 Anthropic 等提供商会击穿 messages 缓存。
        //   当主模型启用协议层 ToolChoice.FORCE（required/any）时，后端会强制返回 tool_use 且不允许前置文本，
        //   等 stay_silent 工具正式实现后，可在该分支改为提示模型调用 stay_silent 并将完整摘要写入其 reason 参数，
        //   这里对应地从 stay_silent 的 ToolCall 参数中提取摘要（非 FORCE 仍走纯文本输出）。
        // 若模型忽略指令尝试调用工具，视为本次压缩无效。
        if (assistant.content.any { it is LlmOutputContent.ToolCall }) return null

        val summary = assistant.content
            .filterIsInstance<LlmOutputContent.Text>()
            .joinToString("") { it.text }
            .trim()
        if (summary.isEmpty()) return null

        return CompactionCheckpoint(
            agentId = params.agentId,
            cutoffAt = slice.cutoffAt,
            cutoffEventId = slice.cutoffEventId,
            cutoffStepId = slice.cutoffStepId,
            cutoffTaskCompletedAt = slice.cutoffTaskCompletedAt,
            cutoffTaskId = slice.cutoffTaskId,
            summary = summary,
            chatTitle = compactedSnapshot.chatTitle,
            users = compactedSnapshot.users,
            updatedAt = clock.now(),
        )
    }

    private data class CompactionSlice(
        val compactedEvents: List<StoredChatEvent>,
        val compactedSteps: List<AgentStep>,
        val compactedTasks: List<BackgroundTaskRecord>,
        val cutoffAt: Instant,
        val cutoffEventId: Long,
        val cutoffStepId: Long,
        val cutoffTaskCompletedAt: Instant?,
        val cutoffTaskId: Long,
    )

    private sealed interface SliceItem {
        val at: Instant
        val tieBreakerId: Long
        val estimatedTokens: Long

        data class EventItem(
            val stored: StoredChatEvent,
            override val estimatedTokens: Long,
        ) : SliceItem {
            override val at: Instant get() = stored.event.receivedAt
            override val tieBreakerId: Long get() = stored.id
        }

        data class StepItem(
            val step: AgentStep,
            override val estimatedTokens: Long,
        ) : SliceItem {
            override val at: Instant get() = step.at
            override val tieBreakerId: Long get() = step.id
        }

        data class TaskItem(
            val task: BackgroundTaskRecord,
            override val estimatedTokens: Long,
        ) : SliceItem {
            override val at: Instant get() = task.at
            override val tieBreakerId: Long get() = task.id
        }
    }

    /**
     * 按时间从新到旧累计保留约 [CompactionConfig.workingWindowTokens] 的尾部原始条目，
     * 其余较早的事件、后台任务完成记录和完整 step 划入本次压缩切片。
     */
    private fun selectCompactionSlice(
        params: CompactionParams,
        previous: CompactionCheckpoint?,
        storedEvents: List<StoredChatEvent>,
        completedSteps: List<AgentStep>,
        completedTasks: List<BackgroundTaskRecord>,
    ): CompactionSlice? {
        if (storedEvents.isEmpty() && completedSteps.isEmpty() && completedTasks.isEmpty()) return null

        val items = ArrayList<SliceItem>(storedEvents.size + completedSteps.size + completedTasks.size)
        for (stored in storedEvents) {
            val singleProjector = newProjector(params.chatId, params.projectionEnabled)
            singleProjector.accept(stored.event)
            val tokens = params.renderer.render(singleProjector.snapshot()).nodes
                .sumOf(TokenEstimator::estimateEntry)
                .coerceAtLeast(1L)
            items += SliceItem.EventItem(stored, tokens)
        }
        for (step in completedSteps) {
            items += SliceItem.StepItem(step, TokenEstimator.estimateEntry(step).coerceAtLeast(1L))
        }
        for (task in completedTasks) {
            items += SliceItem.TaskItem(task, TokenEstimator.estimateEntry(task).coerceAtLeast(1L))
        }
        // 同毫秒按 id 升序，确保后台任务切片与 loadCompletedAfter 的 (completed_at_ms, id) 复合游标顺序完全一致
        items.sortWith(compareBy<SliceItem> { it.at }.thenBy { it.tieBreakerId })

        val budget = params.compactionConfig.workingWindowTokens
        var retainedTokens = 0L
        var splitIndex = items.size
        for (i in items.lastIndex downTo 0) {
            val itemTokens = items[i].estimatedTokens
            if (retainedTokens + itemTokens > budget && splitIndex < items.size) {
                break
            }
            retainedTokens += itemTokens
            splitIndex = i
        }

        if (splitIndex <= 0) return null

        val toCompact = items.subList(0, splitIndex)
        val compactedEvents = toCompact.filterIsInstance<SliceItem.EventItem>().map { it.stored }
        val compactedSteps = toCompact.filterIsInstance<SliceItem.StepItem>().map { it.step }
        val compactedTasks = toCompact.filterIsInstance<SliceItem.TaskItem>().map { it.task }

        val prevEventId = previous?.cutoffEventId ?: 0L
        val prevStepId = previous?.cutoffStepId ?: 0L
        val prevTaskCompletedAt = previous?.cutoffTaskCompletedAt
        val prevTaskId = previous?.cutoffTaskId ?: 0L
        val newCutoffEventId = compactedEvents.maxOfOrNull { it.id } ?: prevEventId
        val newCutoffStepId = compactedSteps.maxOfOrNull { it.id } ?: prevStepId
        val lastCompactedTask = compactedTasks.maxWithOrNull(
            compareBy<BackgroundTaskRecord> { it.at }.thenBy { it.id },
        )
        val newCutoffTaskCompletedAt = lastCompactedTask?.at ?: prevTaskCompletedAt
        val newCutoffTaskId = lastCompactedTask?.id ?: prevTaskId
        val taskCursorAdvanced = lastCompactedTask != null && (
            prevTaskCompletedAt == null ||
                newCutoffTaskCompletedAt!! > prevTaskCompletedAt ||
                (newCutoffTaskCompletedAt == prevTaskCompletedAt && newCutoffTaskId > prevTaskId)
            )
        if (newCutoffEventId <= prevEventId && newCutoffStepId <= prevStepId && !taskCursorAdvanced) {
            return null
        }

        val newCutoffAt = toCompact.last().at
        return CompactionSlice(
            compactedEvents = compactedEvents,
            compactedSteps = compactedSteps,
            compactedTasks = compactedTasks,
            cutoffAt = newCutoffAt,
            cutoffEventId = newCutoffEventId,
            cutoffStepId = newCutoffStepId,
            cutoffTaskCompletedAt = newCutoffTaskCompletedAt,
            cutoffTaskId = newCutoffTaskId,
        )
    }

    private fun newProjector(
        chatId: String,
        projectionEnabled: Boolean,
        initialTitle: String? = null,
        initialUsers: Map<String, ContextUser> = emptyMap(),
    ): Projector = if (projectionEnabled) {
        FragileProjector(chatId, initialTitle, initialUsers)
    } else {
        AppendOnlyProjector(chatId, initialTitle, initialUsers)
    }

    private class StaticUserEntry(
        override val at: Instant,
        private val text: String,
    ) : TimedEntry {
        override fun toMessages(): List<LlmMessage> =
            listOf(LlmMessage.User(listOf(LlmInputContent.Text(text))))
    }

    private class NoOpCompactionTool(
        delegate: AgentTool,
    ) : AgentTool {
        override val name: String = delegate.name
        override val description: String? = delegate.description
        override val parameters = delegate.parameters

        // 透传 backgroundPolicy 让 toLlmTool() 产出的 schema（含可选 intention）与主对话字节级一致，避免击穿前缀缓存
        override val backgroundPolicy: ToolBackgroundPolicy = delegate.backgroundPolicy

        override suspend fun execute(
            arguments: JsonElement,
            context: ToolExecutionContext,
        ): ToolOutcome = ToolOutcome(
            content = listOf(
                LlmInputContent.Text("Tool calls are disabled during compaction; output plain-text summary only."),
            ),
            // 压缩阶段禁止工具调用：故意设 stillWorking = false 让循环立刻停下，外层检测到 ToolCall 后直接判本次压缩无效
            stillWorking = false,
        )
    }

    private class NothingToCompactException(message: String) : Exception(message)

    companion object {
        const val COMPACTION_PROMPT_TEMPLATE = "compaction-trailing.peb.md"
        const val DEFAULT_MAX_ATTEMPTS = 3
        val DEFAULT_RETRY_DELAY: Duration = 10.seconds
    }
}
