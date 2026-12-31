package ink.chyk.edelweiss.agent.session

import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmTool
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

    suspend fun snapshot(): RequestSnapshot {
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
        val call = template.copy(input = JsonArray(inputs.map { it.input }))
        return RequestSnapshot(context, call, overhead, inputs.map { it.tokens })
    }
}

internal class RequestSnapshot(
    val context: SessionContext,
    val call: LlmCall,
    val overhead: Long,
    val costs: List<Long>,
) {
    val tokens = overhead + costs.sum()
}
