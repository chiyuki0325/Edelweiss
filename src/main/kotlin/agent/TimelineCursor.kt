package ink.chyk.edelweiss.agent

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/**
 * 时间线压缩游标，由条目时间戳（Unix 毫秒）与记录 ID 组成。
 *
 * 异步来源（如后台任务）的完成顺序与启动 ID 顺序无关，单靠 ID 游标会漏掉先启动、后完成的条目；
 * 统一按 `(atMs, id)` 推进并与数据库的毫秒时间戳对齐，确保内存过滤与 SQL 查询语义一致。
 */
@Serializable
data class TimelineCursor(
    val atMs: Long,
    val id: Long,
) : Comparable<TimelineCursor> {
    val at: Instant get() = Instant.fromEpochMilliseconds(atMs)

    override fun compareTo(other: TimelineCursor): Int =
        compareValuesBy(this, other, TimelineCursor::atMs, TimelineCursor::id)

    /** 当前位置是否严格晚于 [cursor]；[cursor] 为 null 时一律视为有效。 */
    fun isAfter(cursor: TimelineCursor?): Boolean = cursor == null || this > cursor

    companion object {
        fun of(at: Instant, id: Long): TimelineCursor =
            TimelineCursor(at.toEpochMilliseconds(), id)

        /** 单调向前推进游标；[candidate] 为 null 或不晚于 [current] 时保持原值。 */
        fun advance(current: TimelineCursor?, candidate: TimelineCursor?): TimelineCursor? = when {
            candidate == null -> current
            current == null || candidate > current -> candidate
            else -> current
        }
    }
}
