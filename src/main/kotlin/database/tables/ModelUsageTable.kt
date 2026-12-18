package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 模型用量小时桶表。
 *
 * 每一行是某个 chat 在某个 UTC 整点内、通过某个模型配置项完成的调用累计。
 * 原始计数只累加不覆盖；缓存率由读取方用命中量和已上报输入量计算。
 */
object ModelUsageTable : Table("model_usage_hourly") {
    val chatId = text("chat_id")
    val hourStartMs = long("hour_start_ms")
    val modelKey = text("model_key")
    val calls = long("calls")
    val inputTokens = long("input_tokens")
    val outputTokens = long("output_tokens")
    val cacheReadTokens = long("cache_read_tokens")
    val cacheMeasuredInputTokens = long("cache_measured_input_tokens")
    val cacheMeasuredCalls = long("cache_measured_calls")

    override val primaryKey = PrimaryKey(chatId, hourStartMs, modelKey)

    init {
        index(false, modelKey, hourStartMs)
    }
}
