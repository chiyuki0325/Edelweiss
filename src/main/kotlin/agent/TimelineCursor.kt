package ink.chyk.edelweiss.agent

import kotlinx.serialization.Serializable

/**
 * 时间线压缩游标，就是最后一条已折进摘要的条目的序号。
 *
 * 序号由全局时钟单调发放，同一时间线条目按它排序，因此游标只需要一个值。
 */
@Serializable
data class TimelineCursor(
    val seq: Long,
) : Comparable<TimelineCursor> {
    override fun compareTo(other: TimelineCursor): Int =
        seq.compareTo(other.seq)

    /** 当前位置是否严格晚于 [cursor]；[cursor] 为 null 时一律视为有效。 */
    fun isAfter(cursor: TimelineCursor?): Boolean = cursor == null || this > cursor

    companion object {
        fun of(seq: Long): TimelineCursor = TimelineCursor(seq)

        /** 单调向前推进游标；[candidate] 为 null 或不晚于 [current] 时保持原值。 */
        fun advance(current: TimelineCursor?, candidate: TimelineCursor?): TimelineCursor? = when {
            candidate == null -> current
            current == null || candidate > current -> candidate
            else -> current
        }
    }
}
