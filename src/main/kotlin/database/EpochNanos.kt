package ink.chyk.edelweiss.database

import kotlin.time.Instant

internal const val NANOS_PER_MILLI = 1_000_000L
internal const val NANOS_PER_SECOND = 1_000_000_000L

/** 将 [Instant] 转为有符号 64 位 Unix 纳秒时间戳，超出可表示范围时抛出 [ArithmeticException]。 */
internal fun Instant.toEpochNanos(): Long =
    Math.addExact(Math.multiplyExact(epochSeconds, NANOS_PER_SECOND), nanosecondsOfSecond.toLong())

/** 从有符号 64 位 Unix 纳秒时间戳还原 [Instant]，保留完整纳秒精度。 */
internal fun instantFromEpochNanos(epochNanos: Long): Instant {
    val seconds = Math.floorDiv(epochNanos, NANOS_PER_SECOND)
    val nanos = Math.floorMod(epochNanos, NANOS_PER_SECOND).toInt()
    return Instant.fromEpochSeconds(seconds, nanos)
}

/** 将旧库的 Unix 毫秒值无损放大为纳秒，溢出时直接失败。 */
internal fun millisToNanosExact(epochMs: Long): Long =
    Math.multiplyExact(epochMs, NANOS_PER_MILLI)
