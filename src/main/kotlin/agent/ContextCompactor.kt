package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory

/** 一次自动压缩尝试的结果。 */
enum class CompactionOutcome {
    /** 摘要已落盘并应用到内存上下文。 */
    Compacted,

    /** 工作窗口已覆盖全部未压缩条目，本次跳过且不算失败。 */
    NothingToCompact,

    /** 重试耗尽或落盘失败；调用方应在本轮 run 内停止继续尝试。 */
    Failed,
}

/**
 * 一个 agent 的上下文压缩执行器。
 *
 * 由 [AgentRegistry] 在创建 agent 时装配，持有同一份 [AgentContext]、压缩模型和工具 schema。
 * 压缩由 [ContextBudgetHook] 在 step 边界触发，或由 [Agent.compact] 手动触发，都经 [compactionJob] 在后台执行：
 * 先从各 [CompactableTimeline] 切出前缀，直接发一次内部 [LlmCall] 生成摘要，落盘后交给 [AgentContext.applyCompaction] 推进游标。
 *
 * 摘要始终由主模型（`[AgentSpec.model]`）来写：保持 `tools -> system -> messages` 和 `tool_choice` 与刚才的 step 一致，以命中前缀 KV 缓存。
 * `tool_choice` 来自模型配置，压缩请求走同一个 [LlmApi] 实例，所以自然一致。
 *
 * 摘要默认从纯文本里提取，模型输出 ToolCall 会被判为无效并重试。主模型配置了 [ToolChoice.FORCE] 时这条路走不通：
 * 提供商强制工具调用、不允许纯文本。压缩请求不能改 `tool_choice`，也不能换 tools 列表：Anthropic 把 tools、system、
 * messages 和 tool_choice 一起算作缓存键，改了其中任何一项，前面已经算热的缓存就失效了。
 * 所以只能借调用方在 [AgentCompactionSpec.forcedSummaryTool] 里声明的工具，把摘要写进它的某个字符串参数，
 * 再从 ToolCall 参数里取出来。因为不经过工具执行循环，这个调用没有副作用。
 */
class ContextCompactor(
    private val context: AgentContext,
    private val compactionLlm: LlmApi,
    private val chatId: String,
    private val tools: List<LlmTool>,
    private val spec: AgentCompactionSpec,
    /** 附在待压缩记录后面的提示词；由 [AgentRegistry] 从配方里取出来、包成不带参数的闭包。 */
    private val instructionPrompt: suspend () -> String,
    private val repository: AgentCompactionRepository,
    /** 模型物理上下文窗口（token 数）；待压缩前缀超过其安全上限时从最旧处掐头跳过。 */
    private val contextWindowTokens: Long = ModelConfig.DEFAULT_CONTEXT_WINDOW_TOKENS,
    private val clock: Clock = Clock.System,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val safeWindowTokens: Long = safeContextWindow(contextWindowTokens)
    private val toolsTokens: Long = TokenEstimator.estimateTools(tools)

    /**
     * FORCE 下借来承载摘要的工具；工具列表里没有它，或者它没有声明携载参数时为 null。
     *
     * 为 null 时只能走纯文本，而 FORCE 下纯文本永远出不来，压缩会一直失败。
     */
    private val summaryTool: ForcedSummaryTool? = spec.forcedSummaryTool?.takeIf { candidate ->
        tools.any { tool ->
            tool.name == candidate.name &&
                tool.parameters["properties"]?.jsonObject?.containsKey(candidate.argument) == true
        }
    }

    init {
        require(contextWindowTokens > 0) { "contextWindowTokens must be positive" }
        if (spec.maxContextTokens > safeWindowTokens) {
            logger.warn(
                "Compaction maxContextTokens ({}) exceeds model safe context window ({} of {}): " +
                    "pre-step sync compaction will trigger before maxContextTokens; check model contextWindowTokens: agentId={}",
                spec.maxContextTokens,
                safeWindowTokens,
                contextWindowTokens,
                context.agentId,
            )
        }
        if (compactionLlm.config.toolChoice == ToolChoice.FORCE && summaryTool == null) {
            logger.error(
                "Compaction cannot succeed under tool choice FORCE: no usable forcedSummaryTool " +
                    "(declared={}, tools={}): agentId={}",
                spec.forcedSummaryTool,
                tools.map { it.name },
                context.agentId,
            )
        }
    }

    /** 触发压缩的水位，供 [AgentLoop] 在 step 边界判断要不要压。 */
    val maxContextTokens: Long get() = spec.maxContextTokens

    private val stateLock = Mutex()
    private var inFlight: Deferred<CompactionOutcome>? = null

    /**
     * 拿到正在进行的压缩任务，没有就用 [scope] 起一个。
     *
     * 自动压缩和手动压缩共用这一个槽位：同一个 agent 同一时间只压一次，
     * 不会两边从同一个旧检查点各压一遍。[onOutcome] 在任务跑完时调用，调用方用它记自己的账。
     */
    suspend fun compactionJob(
        scope: CoroutineScope,
        onOutcome: (CompactionOutcome) -> Unit = {},
    ): Deferred<CompactionOutcome> = stateLock.withLock {
        inFlight ?: scope.async(start = CoroutineStart.LAZY) { compact(onOutcome) }
            .also { job ->
                inFlight = job
                job.start()
            }
    }

    private suspend fun compact(onOutcome: (CompactionOutcome) -> Unit): CompactionOutcome {
        try {
            return compactIfNeeded().also(onOutcome)
        } finally {
            // 任务被取消时也要把位置让出来，否则这个 agent 之后再也起不了压缩。
            withContext(NonCancellable) { stateLock.withLock { inFlight = null } }
        }
    }

    /**
     * 执行一次压缩，失败时按 [AgentCompactionSpec.maxAttempts] / `retryDelay` 重试。
     *
     * 重试只覆盖“切片 + 生成摘要 + 保存检查点”这条链路；[AgentContext.applyCompaction]
     * 失败时不重试——盘上已经有新检查点，重启恢复会以它为准。
     * 压缩由 [ContextBudgetHook] 派发到后台执行，写盘和应用到内存之间不可取消。
     */
    private suspend fun compactIfNeeded(): CompactionOutcome {
        var lastError: Exception? = null
        for (attempt in 1..spec.maxAttempts) {
            val checkpoint = try {
                buildCheckpoint()
            } catch (error: CancellationException) {
                throw error
            } catch (error: NothingToCompactException) {
                logger.debug("Skipping compaction for {}: {}", context.agentId, error.message)
                return CompactionOutcome.NothingToCompact
            } catch (error: Exception) {
                lastError = error
                logger.warn(
                    "Compaction attempt failed: agentId={} attempt={}/{} error={}",
                    context.agentId, attempt, spec.maxAttempts,
                    error.message ?: error::class.simpleName,
                )
                if (attempt < spec.maxAttempts && spec.retryDelay > Duration.ZERO) {
                    delay(spec.retryDelay)
                }
                continue
            }
            // 压缩在后台跑，写盘和应用到内存之间不能被打断：中途取消会让盘上的检查点比内存里的新，
            // 之后同一次进程里的压缩就会从旧的内存检查点出发，把已经压过的条目再压一遍。
            return withContext(NonCancellable) {
                try {
                    repository.save(checkpoint)
                    context.applyCompaction(checkpoint)
                    CompactionOutcome.Compacted
                } catch (error: Exception) {
                    logger.error(
                        "Compaction committed to storage but failed to apply: agentId={}",
                        context.agentId, error,
                    )
                    CompactionOutcome.Failed
                }
            }
        }
        logger.error(
            "Compaction gave up after {} attempts: agentId={}",
            spec.maxAttempts, context.agentId, lastError,
        )
        return CompactionOutcome.Failed
    }

    //region 切片与请求组装

    /**
     * 按全局保留窗口切片并生成压缩摘要；无需压缩时抛 [NothingToCompactException]。
     *
     * 每条时间线的候选各自有序，所以保留窗口不必归并成一条全局序列：各线末尾各放一个游标，
     * 每轮取序号最大的一条划进窗口，直到累计 token 超过 `workingWindowTokens`。
     * 游标停在哪儿，就说明这条线压到哪儿；游标之前的部分就是拿去写摘要的前缀。
     */
    private suspend fun buildCheckpoint(): CompactionCheckpoint {
        val previous = context.currentCheckpoint()
        val timelines = context.compactableTimelines

        // 每条时间线只加载一次数据；候选估算和之后的切片都从同一个会话里出。
        val sessions = timelines.map { timeline ->
            val after = previous?.cursors?.get(timeline.key)
            val state = previous?.states?.get(timeline.key)
            timeline.prepareCompaction(after, state)
        }
        val candidates = sessions.map { it.candidates }
        if (candidates.all { it.isEmpty() }) {
            throw NothingToCompactException("no uncompacted entries")
        }

        val system = context.systemPrompt()
        val systemTokens = TokenEstimator.estimateContext(system, emptyList())
        val workingWindowCeiling = (safeWindowTokens - systemTokens - toolsTokens).coerceAtLeast(0L)

        // cut[i] 是第 i 条时间线保留窗口的起点（含）；初值等于长度，表示这条线全都进前缀。
        val cut = IntArray(candidates.size) { candidates[it].size }
        // 序号全局唯一；仍以来源下标兜底，保证比较器是全序。
        val newest = compareBy<Int>({ candidates[it][cut[it] - 1].cursor.seq }, { it })
        var retainedTokens = 0L
        var retainedCount = 0
        // 保留窗口：至少保留最新一条；后续条目累计超过 workingWindowTokens 时连同超标那条一起留住，
        // 但若纳入该条会直接撑破模型安全窗口，则在此之前停下，把它划进待压前缀。
        while (true) {
            val best = cut.indices.filter { cut[it] > 0 }.maxWithOrNull(newest) ?: break
            val entryTokens = candidates[best][cut[best] - 1].estimatedTokens
            if (retainedCount > 0 && retainedTokens.coerceAtLeast(0L) + entryTokens.coerceAtLeast(0L) > workingWindowCeiling) {
                break
            }
            retainedTokens += entryTokens
            retainedCount++
            cut[best]--
            if (retainedTokens > spec.workingWindowTokens) break
        }
        if (cut.all { it == 0 }) throw NothingToCompactException("working window covers all entries")

        // 全局最后一条被压走的候选的序号。
        val cutoffSeq = cut.indices
            .filter { cut[it] > 0 }
            .maxOf { i -> candidates[i][cut[i] - 1].cursor.seq }

        val instruction = instructionPrompt().trim() + summaryTool?.let(::forcedSummaryInstruction).orEmpty()
        val instructionMessage = LlmMessage.User(listOf(LlmInputContent.Text(instruction)))

        // 按模型物理窗口的安全上限核算本次压缩能装下的前缀预算；
        // 日常积压落在预算内时一字不丢，离线/重启积压超窗时从最旧处掐头跳过，保住最近一整个真实窗口。
        val previousSummaryTokens = previous?.summary?.takeIf { it.isNotBlank() }
            ?.let(AgentContext::estimateSummaryTokens) ?: 0L
        val fixedOverhead = systemTokens +
            toolsTokens +
            previousSummaryTokens +
            TokenEstimator.estimateMessage(instructionMessage)
        val prefixBudget = (safeWindowTokens - fixedOverhead).coerceAtLeast(0L)

        var totalPrefixTokens = 0L
        for (i in candidates.indices) {
            for (j in 0 until cut[i]) {
                totalPrefixTokens += candidates[i][j].estimatedTokens
            }
        }

        val trimmedOlderHistory = totalPrefixTokens > prefixBudget
        val start = if (!trimmedOlderHistory) {
            IntArray(candidates.size) { 0 }
        } else {
            val effectiveBudget = (prefixBudget - AgentContext.trimmedHistoryNoticeTokens()).coerceAtLeast(0L)
            val keptStart = cut.copyOf()
            val newestPrefix = compareBy<Int>({ candidates[it][keptStart[it] - 1].cursor.seq }, { it })
            var keptPrefixTokens = 0L
            while (true) {
                val best = keptStart.indices.filter { keptStart[it] > 0 }.maxWithOrNull(newestPrefix) ?: break
                // 投影模式下编辑/撤回的估算增量可能为负，反向配额按非负计，避免被跳过段改写抵消预算。
                val itemTokens = candidates[best][keptStart[best] - 1].estimatedTokens.coerceAtLeast(0L)
                if (keptPrefixTokens + itemTokens > effectiveBudget) break
                keptPrefixTokens += itemTokens
                keptStart[best]--
            }
            logger.warn(
                "Compaction prefix exceeded safe model window; skipping oldest uncompacted entries: " +
                    "agentId={} totalPrefixTokens={} keptPrefixTokens={} prefixBudget={} contextWindowTokens={} skippedEntries={}",
                context.agentId,
                totalPrefixTokens,
                keptPrefixTokens,
                effectiveBudget,
                contextWindowTokens,
                keptStart.sum(),
            )
            keptStart
        }

        val cursors = LinkedHashMap(previous?.cursors.orEmpty())
        val states = LinkedHashMap(previous?.states.orEmpty())
        val entriesByTimeline = ArrayList<List<TimelineEntry>>(timelines.size)
        var advanced = false
        for ((index, session) in sessions.withIndex()) {
            val key = timelines[index].key
            val cursor = cut[index].takeIf { position -> position > 0 }
                ?.let { position -> candidates[index][position - 1].cursor }
            if (cursor == null) {
                entriesByTimeline.add(emptyList())
                continue
            }
            val skipUpTo = start[index].takeIf { position -> position > 0 }
                ?.let { position -> candidates[index][position - 1].cursor }
            val slice = session.slice(cursor, skipUpTo)
            if (slice.newCursor != cursors[key]) advanced = true
            cursors[key] = slice.newCursor
            if (slice.state != null) {
                states[key] = slice.state
            } else {
                states.remove(key)
            }
            entriesByTimeline.add(slice.entries)
        }
        if (!advanced) throw NothingToCompactException("no timeline cursor advanced")

        val messages = context.buildCompactionPrefix(
            entriesByTimeline = entriesByTimeline,
            previous = previous,
            trimmedOlderHistory = trimmedOlderHistory,
        )
        val fullMessages = messages + instructionMessage

        val assistant = execute(LlmCall(messages = fullMessages, system = system, tools = tools))
            ?: throw CompactionInvalidOutputException("LLM stream finished without a completed result")
        val summary = summaryTool?.let { extractFromToolCall(assistant, it) } ?: extractPlainText(assistant)

        return CompactionCheckpoint(
            agentId = context.agentId,
            cutoffSeq = cutoffSeq,
            cursors = cursors,
            states = states,
            summary = summary,
            updatedAt = clock.now(),
        )
    }

    private fun extractPlainText(assistant: LlmMessage.Assistant): String {
        if (assistant.content.any { it is LlmOutputContent.ToolCall }) {
            throw CompactionInvalidOutputException("compaction model returned a tool call")
        }
        val text = assistant.content
            .filterIsInstance<LlmOutputContent.Text>()
            .joinToString("") { it.text }
            .trim()
        if (text.isEmpty()) throw CompactionInvalidOutputException("compaction model returned empty summary")
        return text
    }

    private fun extractFromToolCall(assistant: LlmMessage.Assistant, carrier: ForcedSummaryTool): String {
        val calls = assistant.content.filterIsInstance<LlmOutputContent.ToolCall>()
        val call = calls.singleOrNull()
            ?: throw CompactionInvalidOutputException("compaction model returned ${calls.size} tool calls")
        if (call.name != carrier.name) {
            throw CompactionInvalidOutputException(
                "compaction model called ${call.name} instead of ${carrier.name}",
            )
        }
        val summary = ((call.arguments as? JsonObject)?.get(carrier.argument) as? JsonPrimitive)
            ?.contentOrNull
            ?.trim()
        if (summary.isNullOrEmpty()) {
            throw CompactionInvalidOutputException("${carrier.name} call carried no ${carrier.argument}")
        }
        return summary
    }

    private suspend fun execute(call: LlmCall): LlmMessage.Assistant? {
        var completed: List<LlmOutputContent>? = null
        compactionLlm.execute(call, chatId).collect { event ->
            if (event is LlmEvent.Completed) completed = event.result.content
        }
        return completed?.let(LlmMessage::Assistant)
    }

    //endregion

    private class NothingToCompactException(message: String) : Exception(message)

    private class CompactionInvalidOutputException(message: String) : Exception(message)

    private fun forcedSummaryInstruction(carrier: ForcedSummaryTool): String =
        "\n\nThis request requires a tool call. Call ${carrier.name} once and put the complete summary in " +
            "its ${carrier.argument} argument. DO NOT WRITE THE SUMMARY AS PLAIN TEXT."
}
