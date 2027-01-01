package ink.chyk.edelweiss.agent.session

import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmTool
import ink.chyk.edelweiss.llm.LlmUsage
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/** 同一 agent 的预算检查和推理共用渲染结果。每次只保留有效尾部，已压缩的原文随之释放。 */
internal class SessionRequests(
    private val session: Session,
    private val model: String,
    system: String,
    tools: List<LlmTool>,
    val renderer: ItemRenderer?,
) {
    private val template = LlmCall(JsonArray(emptyList()), system, tools)
    private val overhead = TokenEstimator.estimateCall(template)

    /** 同一个 Session 内，压缩切点和已计量尾部的最后一条 ID 共同确定有效前缀。 */
    private data class Measurement(
        val through: Long?,
        val tailSize: Int,
        val lastId: Long?,
        val tokens: Long,
    ) {
        fun matches(context: SessionContext): Boolean =
            through == context.compaction?.through && context.tail.getOrNull(tailSize - 1)?.id == lastId
    }

    @Volatile private var measurement: Measurement? = null

    fun recordUsage(snapshot: RequestSnapshot, saved: List<SessionRecord>, usage: LlmUsage?) {
        if (usage == null || usage.inputTokens <= 0 || usage.outputTokens < 0 ||
            usage.inputTokens > Long.MAX_VALUE - usage.outputTokens) {
            measurement = null
            return
        }
        val context = snapshot.context
        // 没有输出计量时只锚定已上报的输入，落盘输出与后续工具结果一起估算。
        val includeOutput = saved.isNotEmpty() && usage.outputTokens > 0
        measurement = Measurement(
            through = context.compaction?.through,
            tailSize = context.tail.size + if (includeOutput) saved.size else 0,
            lastId = if (includeOutput) saved.last().id else context.tail.lastOrNull()?.id,
            tokens = (usage.inputTokens - snapshot.trailingTokens).coerceAtLeast(0) +
                if (includeOutput) usage.outputTokens else 0,
        )
    }

    private class Cache(
        val through: Long? = null,
        val prefix: List<Rendered> = emptyList(),
        val tail: Map<Long, Rendered> = emptyMap(),
    )

    @Volatile private var cached: Cache? = Cache()

    @Synchronized
    fun clear() {
        cached = null
    }

    private class Rendered(val input: JsonElement) {
        val tokens = TokenEstimator.estimateItem(input)
    }

    suspend fun snapshot(trailingPrompt: String? = null): RequestSnapshot {
        val context = session.context(model)
        val prior = cached ?: error("Agent closed")
        val through = context.compaction?.through
        val prefix = if (prior.through == through) prior.prefix else {
            context.compaction?.replacement.orEmpty().map { Rendered(it.render(renderer)) }
        }
        val tail = context.tail.associate { record ->
            record.id to (prior.tail[record.id] ?: Rendered((record.entry as Item).render(renderer)))
        }
        synchronized(this) { if (cached != null) cached = Cache(through, prefix, tail) }
        val inputs = prefix + tail.values
        val trailing = trailingPrompt?.let { Rendered(inputMessage("developer", it).toJson()) }
        val input = inputs.mapTo(ArrayList<JsonElement>(inputs.size + 1)) { it.input }
        if (trailing != null) input.add(trailing.input)
        val call = template.copy(input = JsonArray(input))
        val measured = measurement?.takeIf { it.matches(context) }
        return RequestSnapshot(
            context, call, overhead, inputs.map { it.tokens },
            trailingTokens = trailing?.tokens ?: 0,
            measuredCount = measured?.let { prefix.size + it.tailSize } ?: 0,
            measuredTokens = measured?.tokens ?: overhead,
        )
    }
}

internal class RequestSnapshot(
    val context: SessionContext,
    val call: LlmCall,
    private val overhead: Long,
    costs: List<Long>,
    val trailingTokens: Long,
    private val measuredCount: Int,
    private val measuredTokens: Long,
) {
    private val sums = LongArray(costs.size + 1).apply {
        for (i in costs.indices) this[i + 1] = this[i] + costs[i]
    }

    val tokens = inputTokens(costs.size).coerceAtMost(Long.MAX_VALUE - trailingTokens) + trailingTokens

    /** 只有包含整个已计量前缀的请求才能沿用上游用量。切进前缀时仍需本地估算。 */
    fun inputTokens(count: Int): Long {
        if (count < measuredCount) return overhead + sums[count]
        val extra = sums[count] - sums[measuredCount]
        return measuredTokens.coerceAtMost(Long.MAX_VALUE - extra) + extra
    }

    fun retainedTokens(count: Int): Long = sums.last() - sums[count]

    fun localTokens(count: Int): Long = sums[count]
}
