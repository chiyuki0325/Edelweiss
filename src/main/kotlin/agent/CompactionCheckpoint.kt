package ink.chyk.edelweiss.agent

import kotlin.time.Instant
import kotlinx.serialization.json.JsonElement

/**
 * 一次上下文压缩落盘的检查点（每个 agent 一条，后续压缩原地覆写，不膨胀）。
 *
 * [cutoffSeq] 是这次被压进摘要的最后一条记录的序号；
 * [cursors] 按时间线来源的 `key` 记录各自已经压到的序号；
 * [states] 按同一套 key 记录带派生状态的时间线在切点时刻的状态种子（追加式来源不写入）。
 * 两者都按 key 索引，新增时间线源时无须改动表结构。
 */
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffSeq: Long,
    val cursors: Map<String, TimelineCursor> = emptyMap(),
    val states: Map<String, JsonElement> = emptyMap(),
    val summary: String,
    val updatedAt: Instant,
) {
    fun cursor(key: String): TimelineCursor? = cursors[key]

    fun state(key: String): JsonElement? = states[key]
}
