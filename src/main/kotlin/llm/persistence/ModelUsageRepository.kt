package ink.chyk.edelweiss.llm.persistence

import ink.chyk.edelweiss.database.tables.ModelUsageTable
import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.llm.LlmUsage
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

/** 一个 chat 在某个 UTC 整点内通过某个模型配置项产生的用量累计。 */
data class ModelUsageBucket(
    val chatId: String,
    val hourStartNs: Long,
    val modelKey: String,
    val calls: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheMeasuredInputTokens: Long,
    val cacheMeasuredCalls: Long,
) {
    /** 只在提供方上报过缓存字段的调用中计算；没有任何可测输入时为 null。 */
    val cacheHitRate: Double?
        get() = cacheMeasuredInputTokens
            .takeIf { it > 0L }
            ?.let { cacheReadTokens.toDouble() / it }
}

/**
 * 模型用量小时桶的 DB 访问层。
 *
 * 每次完成的模型调用按 (chat, UTC 整点, 模型配置项) 做一次原子累加；
 * 查询返回原始桶与覆盖计数，缓存率不落盘，避免浮点累计误差。
 */
class ModelUsageRepository(
    private val database: Database,
    private val clock: Clock = Clock.System,
) {
    suspend fun record(
        modelKey: String,
        chatId: String,
        usage: LlmUsage,
        at: Instant = clock.now(),
    ) {
        require(modelKey.isNotBlank()) { "modelKey must not be blank" }
        require(chatId.isNotBlank()) { "chatId must not be blank" }
        require(usage.inputTokens >= 0 && usage.outputTokens >= 0) {
            "token counts must not be negative"
        }
        val hourStartNs = hourStartNs(at)
        val cacheRead = usage.cacheReadTokens
        val measured = cacheRead != null
        val measuredInput = if (measured) usage.inputTokens else 0L
        val measuredCalls = if (measured) 1L else 0L
        val cacheReadDelta = cacheRead ?: 0L

        withContext(Dispatchers.IO) {
            transaction(database) {
                ModelUsageTable.upsert(
                    ModelUsageTable.chatId,
                    ModelUsageTable.hourStartNs,
                    ModelUsageTable.modelKey,
                    onUpdate = {
                        it[ModelUsageTable.calls] = ModelUsageTable.calls + 1L
                        it[ModelUsageTable.inputTokens] = ModelUsageTable.inputTokens + usage.inputTokens
                        it[ModelUsageTable.outputTokens] = ModelUsageTable.outputTokens + usage.outputTokens
                        it[ModelUsageTable.cacheReadTokens] = ModelUsageTable.cacheReadTokens + cacheReadDelta
                        it[ModelUsageTable.cacheMeasuredInputTokens] =
                            ModelUsageTable.cacheMeasuredInputTokens + measuredInput
                        it[ModelUsageTable.cacheMeasuredCalls] =
                            ModelUsageTable.cacheMeasuredCalls + measuredCalls
                    },
                ) {
                    it[ModelUsageTable.chatId] = chatId
                    it[ModelUsageTable.hourStartNs] = hourStartNs
                    it[ModelUsageTable.modelKey] = modelKey
                    it[ModelUsageTable.calls] = 1L
                    it[ModelUsageTable.inputTokens] = usage.inputTokens
                    it[ModelUsageTable.outputTokens] = usage.outputTokens
                    it[ModelUsageTable.cacheReadTokens] = cacheReadDelta
                    it[ModelUsageTable.cacheMeasuredInputTokens] = measuredInput
                    it[ModelUsageTable.cacheMeasuredCalls] = measuredCalls
                }
            }
        }
    }

    /** 按任意条件过滤小时桶；时间为 UTC 整点纳秒时间戳，区间左闭右开。 */
    suspend fun load(
        chatId: String? = null,
        modelKey: String? = null,
        fromHourNs: Long? = null,
        untilHourNs: Long? = null,
    ): List<ModelUsageBucket> = withContext(Dispatchers.IO) {
        val conditions = buildList<Op<Boolean>> {
            chatId?.let { add(ModelUsageTable.chatId eq it) }
            modelKey?.let { add(ModelUsageTable.modelKey eq it) }
            fromHourNs?.let { add(ModelUsageTable.hourStartNs greaterEq it) }
            untilHourNs?.let { add(ModelUsageTable.hourStartNs less it) }
        }
        val rows = transaction(database) {
            var query = ModelUsageTable.selectAll()
            if (conditions.isNotEmpty()) {
                query = query.where { conditions.reduce { left, right -> left and right } }
            }
            query.map(::toBucket)
        }
        rows.sortedWith(compareBy({ it.chatId }, { it.hourStartNs }, { it.modelKey }))
    }

    private fun toBucket(row: org.jetbrains.exposed.v1.core.ResultRow) = ModelUsageBucket(
        chatId = row[ModelUsageTable.chatId],
        hourStartNs = row[ModelUsageTable.hourStartNs],
        modelKey = row[ModelUsageTable.modelKey],
        calls = row[ModelUsageTable.calls],
        inputTokens = row[ModelUsageTable.inputTokens],
        outputTokens = row[ModelUsageTable.outputTokens],
        cacheReadTokens = row[ModelUsageTable.cacheReadTokens],
        cacheMeasuredInputTokens = row[ModelUsageTable.cacheMeasuredInputTokens],
        cacheMeasuredCalls = row[ModelUsageTable.cacheMeasuredCalls],
    )

    private fun hourStartNs(at: Instant): Long {
        val ns = at.toEpochNanos()
        return ns - Math.floorMod(ns, HOUR_NS)
    }

    private companion object {
        const val HOUR_NS = 3_600_000_000_000L
    }
}
