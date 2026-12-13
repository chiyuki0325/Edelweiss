package ink.chyk.edelweiss.agent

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
import kotlinx.coroutines.delay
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
 * 压缩在 [AgentLoop] 的 step 边界被同步调用：先从各 [CompactableTimeline] 切出前缀，
 * 直接发一次内部 [LlmCall] 生成摘要，落盘后交给 [AgentContext.applyCompaction] 推进游标。
 *
 * 复用主模型时保持 `tools -> system -> messages` 与刚才的 step 一致，以命中前缀 KV 缓存；
 * 因为这里不经过工具执行循环，模型即便输出 ToolCall 也不会产生副作用，只会被判为无效输出并重试。
 */
class ContextCompactor(
    private val context: AgentContext,
    private val compactionLlm: LlmApi,
    private val reuseMainModel: Boolean,
    private val tools: List<LlmTool>,
    private val spec: AgentCompactionSpec,
    private val repository: AgentCompactionRepository,
    private val clock: Clock = Clock.System,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 触发压缩的水位，供 [AgentLoop] 在 step 边界判断要不要压。 */
    val maxContextTokens: Long get() = spec.maxContextTokens

    /**
     * 执行一次压缩，失败时按 [AgentCompactionSpec.maxAttempts] / `retryDelay` 重试。
     *
     * 重试只覆盖“切片 + 生成摘要 + 保存检查点”这条链路；[AgentContext.applyCompaction]
     * 失败时不重试——盘上已经有新检查点，重启恢复会以它为准。
     */
    suspend fun compactIfNeeded(): CompactionOutcome {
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
            return try {
                repository.save(checkpoint)
                context.applyCompaction(checkpoint)
                CompactionOutcome.Compacted
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.error(
                    "Compaction committed to storage but failed to apply: agentId={}",
                    context.agentId, error,
                )
                CompactionOutcome.Failed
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
        val instruction = spec.instructionPrompt().trim()
        val fullMessages = messages + LlmMessage.User(listOf(LlmInputContent.Text(instruction)))
        val system = if (reuseMainModel) context.systemPrompt() else COMPRESSOR_SYSTEM_PROMPT
        val callTools = if (reuseMainModel) tools else emptyList()

        val assistant = execute(LlmCall(messages = fullMessages, system = system, tools = callTools))
            ?: throw CompactionInvalidOutputException("LLM stream finished without a completed result")
        if (assistant.content.any { it is LlmOutputContent.ToolCall }) {
            throw CompactionInvalidOutputException("compaction model returned a tool call")
        }
        val summary = assistant.content
            .filterIsInstance<LlmOutputContent.Text>()
            .joinToString("") { it.text }
            .trim()
        if (summary.isEmpty()) {
            throw CompactionInvalidOutputException("compaction model returned empty summary")
        }

        return CompactionCheckpoint(
            agentId = context.agentId,
            cutoffAt = cutoffAt,
            cursors = cursors,
            states = states,
            summary = summary,
            updatedAt = clock.now(),
        )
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
    }
}
