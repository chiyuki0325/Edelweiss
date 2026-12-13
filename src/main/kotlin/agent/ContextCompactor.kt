package ink.chyk.edelweiss.agent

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
 * 复用主模型时保持 `tools -> system -> messages` 和 `tool_choice` 与刚才的 step 一致，以命中前缀 KV 缓存。
 * `tool_choice` 来自模型配置，压缩请求走同一个 [LlmApi] 实例，所以自然一致。
 *
 * 摘要默认从纯文本里提取，模型输出 ToolCall 会被判为无效并重试。主模型配置了 [ToolChoice.FORCE] 时这条路走不通：
 * 提供商强制工具调用、不允许纯文本。压缩请求不能改 `tool_choice`，也不能换 tools 列表：Anthropic 把 tools、system、
 * messages 和 tool_choice 一起算作缓存键，改了其中任何一项，前面已经算热的缓存就失效了。
 * 所以只能让模型调用工具列表里现成的 `stay_silent`，把摘要写进它的 `reason` 参数，再从 ToolCall 参数里取出来。
 * 因为不经过工具执行循环，这个调用没有副作用。
 */
class ContextCompactor(
    private val context: AgentContext,
    private val compactionLlm: LlmApi,
    private val reuseMainModel: Boolean,
    private val tools: List<LlmTool>,
    private val spec: AgentCompactionSpec,
    /** 附在待压缩记录后面的提示词；由 [AgentRegistry] 从配方里取出来、包成不带参数的闭包。 */
    private val instructionPrompt: suspend () -> String,
    private val repository: AgentCompactionRepository,
    private val clock: Clock = Clock.System,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * 摘要改从 `stay_silent` 的 `reason` 参数里取。
     *
     * 需要工具列表里确实有带 `reason` 参数的 `stay_silent`（聊天按 `staySilent.recordReason` 装配）；
     * 没有的话只能走纯文本，而 FORCE 下纯文本永远出不来，压缩会一直失败。
     */
    private val summaryViaStaySilent = reuseMainModel &&
        compactionLlm.config.toolChoice == ToolChoice.FORCE &&
        tools.any { tool ->
            tool.name == STAY_SILENT_TOOL_NAME &&
                tool.parameters["properties"]?.jsonObject?.containsKey(REASON_ARGUMENT) == true
        }

    init {
        if (reuseMainModel && compactionLlm.config.toolChoice == ToolChoice.FORCE && !summaryViaStaySilent) {
            logger.error(
                "Compaction cannot succeed under tool choice FORCE without a reason-capable stay_silent tool: agentId={}",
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

    private data class SliceCandidate(
        val timelineIndex: Int,
        val cursor: TimelineCursor,
        val estimatedTokens: Long,
    )

    /**
     * 按全局保留窗口切片并生成压缩摘要；无需压缩时抛 [NothingToCompactException]。
     *
     * 候选先按 `(atMs, timelineIndex, id)` 排序，与 [AgentContext] 的归并顺序同序；
     * 再从最新往前累计 `workingWindowTokens`，至少保留最新一条，最后把全局前缀
     * 映射回每条时间线各自的 `upTo` 游标。
     */
    private suspend fun buildCheckpoint(): CompactionCheckpoint {
        val previous = context.currentCheckpoint()
        val timelines = context.compactableTimelines

        val candidates = ArrayList<SliceCandidate>()
        for ((index, timeline) in timelines.withIndex()) {
            val after = previous?.cursors?.get(timeline.key)
            val state = previous?.states?.get(timeline.key)
            for (candidate in timeline.listCandidates(after, state)) {
                candidates += SliceCandidate(index, candidate.cursor, candidate.estimatedTokens)
            }
        }
        if (candidates.isEmpty()) throw NothingToCompactException("no uncompacted entries")

        candidates.sortWith(
            compareBy({ it.cursor.atMs }, { it.timelineIndex }, { it.cursor.id }),
        )

        // 保留窗口：从最新往前数，至少留最新一条；budget 只算条目自身，不含 system / 摘要 / trailing。
        var retainedTokens = 0L
        var splitIndex = candidates.size
        for (i in candidates.indices.reversed()) {
            val tokens = candidates[i].estimatedTokens
            retainedTokens += tokens
            splitIndex = i
            if (retainedTokens > spec.workingWindowTokens) break
        }
        if (splitIndex <= 0) throw NothingToCompactException("working window covers all entries")

        val toCompact = candidates.subList(0, splitIndex)
        val cutoffAt = toCompact.last().cursor.at

        val cursors = LinkedHashMap(previous?.cursors.orEmpty())
        val states = LinkedHashMap(previous?.states.orEmpty())
        val entriesByTimeline = ArrayList<List<TimedEntry>>(timelines.size)
        var advanced = false
        for ((index, timeline) in timelines.withIndex()) {
            val upTo = toCompact
                .filter { it.timelineIndex == index }
                .maxOfOrNull { it.cursor }
            if (upTo == null) {
                entriesByTimeline.add(emptyList())
                continue
            }
            val slice = timeline.prepareSlice(
                after = previous?.cursors?.get(timeline.key),
                upTo = upTo,
                previousState = previous?.states?.get(timeline.key),
            )
            if (slice.newCursor != cursors[timeline.key]) advanced = true
            cursors[timeline.key] = slice.newCursor
            if (slice.state != null) {
                states[timeline.key] = slice.state
            } else {
                states.remove(timeline.key)
            }
            entriesByTimeline.add(slice.entries)
        }
        if (!advanced) throw NothingToCompactException("no timeline cursor advanced")

        val messages = context.buildCompactionPrefix(entriesByTimeline, previous)
        val instruction = instructionPrompt().trim() + if (summaryViaStaySilent) STAY_SILENT_INSTRUCTION else ""
        val fullMessages = messages + LlmMessage.User(listOf(LlmInputContent.Text(instruction)))
        val system = if (reuseMainModel) context.systemPrompt() else COMPRESSOR_SYSTEM_PROMPT
        val callTools = if (reuseMainModel) tools else emptyList()

        val assistant = execute(LlmCall(messages = fullMessages, system = system, tools = callTools))
            ?: throw CompactionInvalidOutputException("LLM stream finished without a completed result")
        val summary = if (summaryViaStaySilent) extractFromStaySilent(assistant) else extractPlainText(assistant)

        return CompactionCheckpoint(
            agentId = context.agentId,
            cutoffAt = cutoffAt,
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

    private fun extractFromStaySilent(assistant: LlmMessage.Assistant): String {
        val calls = assistant.content.filterIsInstance<LlmOutputContent.ToolCall>()
        val call = calls.singleOrNull()
            ?: throw CompactionInvalidOutputException("compaction model returned ${calls.size} tool calls")
        if (call.name != STAY_SILENT_TOOL_NAME) {
            throw CompactionInvalidOutputException("compaction model called ${call.name} instead of stay_silent")
        }
        val reason = ((call.arguments as? JsonObject)?.get(REASON_ARGUMENT) as? JsonPrimitive)
            ?.contentOrNull
            ?.trim()
        if (reason.isNullOrEmpty()) {
            throw CompactionInvalidOutputException("stay_silent call carried no reason")
        }
        return reason
    }

    private suspend fun execute(call: LlmCall): LlmMessage.Assistant? {
        var completed: List<LlmOutputContent>? = null
        compactionLlm.execute(call).collect { event ->
            if (event is LlmEvent.Completed) completed = event.result.content
        }
        return completed?.let(LlmMessage::Assistant)
    }

    //endregion

    private class NothingToCompactException(message: String) : Exception(message)

    private class CompactionInvalidOutputException(message: String) : Exception(message)

    private companion object {
        const val COMPRESSOR_SYSTEM_PROMPT = "You are a conversation context compressor."

        /** 与 `tools` 包的 `STAY_SILENT_TOOL_NAME` 同值；这里不反向依赖 `tools` 包。 */
        const val STAY_SILENT_TOOL_NAME = "stay_silent"
        const val REASON_ARGUMENT = "reason"
        const val STAY_SILENT_INSTRUCTION =
            "\n\nThis request requires a tool call. Call stay_silent once and put the complete summary in " +
                "its reason argument. Do not write the summary as plain text."
    }
}
