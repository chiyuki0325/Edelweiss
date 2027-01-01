package ink.chyk.edelweiss.agent.session

import ink.chyk.edelweiss.agent.ObservationContext
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.toJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonArray

/** [history] 按写入顺序回查， [context] 只取最新摘要和未被覆盖的条目。 */
interface Session {
    val agentId: String

    suspend fun append(items: List<Item>): List<SessionRecord>

    suspend fun appendObservation(collect: suspend (ObservationContext) -> List<Item>)

    suspend fun append(item: Item): SessionRecord = append(listOf(item)).single()

    /** 与请求使用的模型名一同落盘，换模型时仅在有效上下文中过滤异源推理项。 */
    suspend fun appendOutput(modelName: String, output: List<JsonObject>): List<SessionRecord> {
        require(modelName.isNotBlank()) { "Missing source model for response output" }
        return append(output.map { ModelItem.fromJson(it, modelName) })
    }

    suspend fun compact(through: Long, replacement: List<Item>): SessionRecord

    /** 读取 (after, through] 内的所有记录，包括已被压缩的原文。 */
    suspend fun history(after: Long = 0, through: Long = Long.MAX_VALUE): List<SessionRecord>

    suspend fun latest(before: Long?, limit: Int): List<SessionRecord>

    suspend fun context(modelName: String): SessionContext
}

/** 保留尾部条目的原始位置，供下一次选择压缩切点。 */
class SessionContext internal constructor(
    val compaction: Compaction?,
    val tail: List<SessionRecord>,
) {
    internal fun unfinishedCalls(): List<ResponseItem.FunctionCall> =
        pendingCalls(tail).values.map { it.decode() as ResponseItem.FunctionCall }

    /** 只构造请求的历史部分。调用方负责确认所选协议允许续接这些条目。 */
    fun input(renderer: ItemRenderer? = null): JsonArray = buildJsonArray {
        compaction?.replacement?.forEach { add(it.render(renderer)) }
        for (record in tail) add((record.entry as Item).render(renderer))
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal fun Item.render(renderer: ItemRenderer?) = when (this) {
    is ModelItem -> JsonUnquotedLiteral(raw)
    is ApplicationItem -> checkNotNull(renderer) { "Missing renderer for $type" }.render(this).toJson()
}

@Serializable
private data class CallHeader(@SerialName("call_id") val callId: String)

private fun ModelItem.callId() = LlmJson.decodeFromString<CallHeader>(raw).callId

/** 压缩不能掩盖仍待恢复的调用，也不能把调用和结果分到切点两侧。 */
internal fun Compaction.validate(previous: Compaction?, prefix: List<SessionRecord>) {
    require(through > (previous?.through ?: 0)) { "Compaction must advance the cutoff" }
    require(prefix.lastOrNull()?.id == through) { "No item at id $through" }
    require(replacement.isNotEmpty() && replacement.all { it !is ModelItem || it.decode() is ResponseItem.Message }) {
        "Expected one or more messages for the replacement prefix"
    }

    val pending = pendingCalls(prefix)
    require(pending.isEmpty()) { "Compaction would cover pending calls: ${pending.keys}" }
}

/** reasoning 和接下来的输出一起保留，工具调用要等所有结果齐全后才能切开。 */
internal fun completePrefixes(records: List<SessionRecord>): List<Int> = buildList {
    pendingCalls(records) { count -> add(count) }
}

private fun pendingCalls(
    prefix: List<SessionRecord>,
    onComplete: ((Int) -> Unit)? = null,
): Map<String, ModelItem> {
    val pending = linkedMapOf<String, ModelItem>()
    for ((index, record) in prefix.withIndex()) {
        val item = record.entry as? ModelItem
        if (item == null) {
            if (pending.isEmpty()) onComplete?.invoke(index + 1)
            continue
        }
        when (item.itemType) {
            "function_call" -> require(pending.put(item.callId(), item) == null) {
                "Duplicate pending call at id ${record.id}"
            }
            "function_call_output" -> require(pending.remove(item.callId()) != null) {
                "Unmatched tool result at id ${record.id}"
            }
        }
        if (pending.isEmpty() && item.itemType != "reasoning") onComplete?.invoke(index + 1)
    }
    return pending
}

class InMemorySession(override val agentId: String) : Session {
    private val mutex = Mutex()
    private val records = mutableListOf<SessionRecord>()
    private var latest: Compaction? = null
    private var lastCompactionId: Long? = null

    override suspend fun append(items: List<Item>) = mutex.withLock { insert(items) }

    override suspend fun appendObservation(collect: suspend (ObservationContext) -> List<Item>) {
        val context = mutex.withLock {
            val scope = ObservationContext(agentId, lastCompactionId)
            insert(collect(scope))
            scope
        }
        context.committed()
    }

    private fun insert(items: List<Item>): List<SessionRecord> {
        val batch = items.mapIndexed { index, item ->
            SessionRecord(records.size.toLong() + index + 1, item)
        }
        records.addAll(batch)
        return batch
    }

    override suspend fun compact(through: Long, replacement: List<Item>): SessionRecord = mutex.withLock {
        val entry = Compaction(through, replacement)
        entry.validate(latest, itemsThrough(through))
        val record = SessionRecord(records.size + 1L, entry)
        records.add(record)
        latest = entry
        lastCompactionId = record.id
        record
    }

    override suspend fun history(after: Long, through: Long) = mutex.withLock {
        records.filter { it.id > after && it.id <= through }
    }

    override suspend fun latest(before: Long?, limit: Int) = mutex.withLock {
        val end = before?.minus(1)?.coerceIn(0, records.size.toLong())?.toInt() ?: records.size
        records.subList((end - limit).coerceAtLeast(0), end).asReversed().toList()
    }

    override suspend fun context(modelName: String) = mutex.withLock {
        SessionContext(latest, itemsThrough(Long.MAX_VALUE).filterNot { record ->
            val item = record.entry as? ModelItem ?: return@filterNot false
            item.itemType == "reasoning" && item.sourceModel != null && item.sourceModel != modelName
        })
    }

    private fun itemsThrough(through: Long): List<SessionRecord> {
        val cutoff = latest?.through ?: 0L
        return records.filter { it.id > cutoff && it.id <= through && it.entry is Item }
    }
}
