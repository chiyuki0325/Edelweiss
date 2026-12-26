package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentLoop
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentRunContext
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.ModelRequest
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.util.ExecutionError
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
 * 先从各 [Timeline] 切出前缀，直接发一次内部 [LlmCall] 生成摘要，交给 [AgentContext.applyCompaction] 持久化并更新内存。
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
    /** 模型物理上下文窗口（token 数）；待压缩前缀超过其安全上限时从最旧处掐头跳过。 */
    private val contextWindowTokens: Long = ModelConfig.DEFAULT_CONTEXT_WINDOW_TOKENS,
    private val clock: Clock = Clock.System,
    private val onEvent: (AgentEvent) -> Unit = {},
    private val runRepository: AgentRunRepository? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val safeWindowTokens: Long = safeContextWindow(contextWindowTokens)
    private val toolsTokens: Long = TokenEstimator.estimateTools(tools)

    /** 只有提供商强制调用工具时才改变摘要的返回格式。 */
    private val summaryTool: ForcedSummaryTool? = if (compactionLlm.config.toolChoice == ToolChoice.FORCE) {
        val carrier = requireNotNull(spec.forcedSummaryTool) {
            "Compaction with tool choice FORCE requires forcedSummaryTool: agentId=${context.agentId}"
        }
        val tool = tools.singleOrNull { it.name == carrier.name }
        val properties = tool?.parameters?.get("properties") as? JsonObject
        val argument = properties?.get(carrier.argument) as? JsonObject
        require(argument?.get("type") == JsonPrimitive("string")) {
            "Compaction with tool choice FORCE requires a string parameter ${carrier.name}.${carrier.argument} " +
                "in the configured tools: agentId=${context.agentId}"
        }
        carrier
    } else null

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
    }

    /** 触发压缩的水位，供 [AgentLoop] 在 step 边界判断要不要压。 */
    val maxContextTokens: Long get() = spec.maxContextTokens

    private val stateLock = Mutex()
    @Volatile private var inFlight: Deferred<CompactionOutcome>? = null
    val isCompacting: Boolean get() = inFlight?.isActive == true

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
        val run = currentCoroutineContext()[AgentRunContext]
        inFlight ?: scope.async(run ?: EmptyCoroutineContext, start = CoroutineStart.LAZY) { compact(onOutcome) }
            .also { job ->
                inFlight = job
                job.start()
            }
    }

    private suspend fun compact(onOutcome: (CompactionOutcome) -> Unit): CompactionOutcome {
        try {
            return compactIfNeeded().also(onOutcome)
        } catch (e: CancellationException) {
            onEvent(AgentEvent.CompactionCancelled)
            throw e
        } finally {
            // 任务被取消时也要把位置让出来，否则这个 agent 之后再也起不了压缩。
            withContext(NonCancellable) { stateLock.withLock { inFlight = null } }
        }
    }

    /**
     * 执行一次压缩，失败时按 [AgentCompactionSpec.maxAttempts] / `retryDelay` 重试。
     *
     * 写入检查点与更新内存一并交给 AgentContext，失败后不重复调用模型。
     */
    private suspend fun compactIfNeeded(): CompactionOutcome {
        var lastError: Exception? = null
        for (attempt in 1..spec.maxAttempts) {
            val checkpoint = try {
                buildCheckpoint(attempt - 1)
            } catch (error: CancellationException) {
                throw error
            } catch (error: NothingToCompactException) {
                logger.debug("Skipping compaction for {}: {}", context.agentId, error.message)
                return CompactionOutcome.NothingToCompact
            } catch (error: Exception) {
                if (error is CompactionInvalidOutputException) recordFailure("validate", error)
                onEvent(AgentEvent.CompactionFailed(error.toString(), attempt < spec.maxAttempts))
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
                    context.applyCompaction(checkpoint)
                    onEvent(AgentEvent.CompactionCompleted(checkpoint))
                    CompactionOutcome.Compacted
                } catch (error: Exception) {
                    recordFailure("commit", error)
                    onEvent(AgentEvent.CompactionFailed(error.toString(), willRetry = false))
                    logger.error(
                        "Failed to commit compaction: agentId={}",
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

    /** 未读区计入保留预算，但切点不能越过读取压缩材料时的已读位置。 */
    private suspend fun buildCheckpoint(attempt: Int): CompactionCheckpoint {
        val history = context.readForCompaction()
        val previous = history.checkpoint
        val leading = history.leading
        val entries = history.entries
        val system = history.system
        val systemTokens = TokenEstimator.estimateContext(system, emptyList())
        val leadingTokens = leading.sumOf { TokenEstimator.estimateEntry(it, context.renderWorkMetadata) }
        val ceiling = (safeWindowTokens - systemTokens - leadingTokens - toolsTokens).coerceAtLeast(0L)
        val sizes = entries.map { TokenEstimator.estimateEntry(it, context.renderWorkMetadata) }
        var cut = entries.size
        var retainedTokens = 0L
        while (cut > 0) {
            val size = sizes[cut - 1]
            if (cut < entries.size && retainedTokens + size > ceiling) break
            retainedTokens += size
            cut--
            if (retainedTokens > spec.workingWindowTokens) break
        }
        while (cut > 0 && entries[cut - 1].seq > history.readUpToSeq) cut--
        if (cut == 0) throw NothingToCompactException("no frozen prefix outside the working window")
        val cutoffSeq = entries[cut - 1].seq

        val instruction = instructionPrompt().trim() + summaryTool?.let(::forcedSummaryInstruction).orEmpty()
        val instructionMessage = LlmMessage.Developer(instruction)

        // 按模型物理窗口的安全上限核算本次压缩能装下的前缀预算；
        // 日常积压落在预算内时一字不丢，离线/重启积压超窗时从最旧处掐头跳过，保住最近一整个真实窗口。
        val previousSummaryTokens = previous?.summary?.takeIf { it.isNotBlank() }
            ?.let(AgentContext::estimateSummaryTokens) ?: 0L
        val fixedOverhead = systemTokens +
            leadingTokens +
            toolsTokens +
            previousSummaryTokens +
            TokenEstimator.estimateMessage(instructionMessage)
        val prefixBudget = (safeWindowTokens - fixedOverhead).coerceAtLeast(0L)

        val prefixTokens = sizes.subList(0, cut).sum()
        var start = 0
        if (prefixTokens > prefixBudget) {
            val budget = (prefixBudget - AgentContext.trimmedHistoryNoticeTokens()).coerceAtLeast(0L)
            var kept = 0L
            start = cut
            while (start > 0 && kept + sizes[start - 1] <= budget) {
                kept += sizes[--start]
            }
            logger.warn("Skipping oldest history: agentId={} skipped={} tokens={} budget={}",
                context.agentId, start, prefixTokens, budget)
        }

        val messages = context.buildPrefix(leading, entries.subList(start, cut), previous, start > 0)
        val fullMessages = messages + instructionMessage

        val call = LlmCall(messages = fullMessages, system = system, tools = tools)
        onEvent(AgentEvent.CompactionStarted(attempt, previous, cutoffSeq, call))
        val assistant = execute(call, attempt)
            ?: throw CompactionInvalidOutputException("LLM stream finished without a completed result")
        val summary = summaryTool?.let { extractFromToolCall(assistant, it) } ?: extractPlainText(assistant)

        return CompactionCheckpoint(
            agentId = context.agentId,
            cutoffSeq = cutoffSeq,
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

    private suspend fun recordFailure(stage: String, error: Exception) {
        runRepository?.issue(
            context.agentId, currentCoroutineContext()[AgentRunContext]?.id, "compaction", stage,
            ExecutionError.from(error, compactionLlm.config.apiKey),
        )
    }

    private suspend fun execute(call: LlmCall, attempt: Int): LlmMessage.Assistant? {
        var completed: List<LlmOutputContent>? = null
        val request = ModelRequest(
            chatId, context.agentId, currentCoroutineContext()[AgentRunContext]?.id,
            attempt = attempt, purpose = RequestPurpose.COMPACTION,
        )
        compactionLlm.execute(call, request).collect { event ->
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
