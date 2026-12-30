package ink.chyk.edelweiss.agent.compaction

/** 模型物理窗口的安全使用比例；留出 20% 给本地估算误差和模型输出。 */
internal const val SAFE_CONTEXT_WINDOW_RATIO = 0.8

/** 根据模型物理窗口计算安全输入上限；前置阻塞压缩与超窗掐头裁剪共用这把尺子。 */
internal fun safeContextWindow(contextWindowTokens: Long): Long =
    (contextWindowTokens * SAFE_CONTEXT_WINDOW_RATIO).toLong().coerceAtLeast(1L)

/** 一份上下文落在哪一档。 */
sealed interface CompactionDecision {
    /** 还很宽裕，不必动它。 */
    data object WithinBudget : CompactionDecision

    /** 到了压缩水位，可以压一次腾空间。 */
    data object Compact : CompactionDecision

    /** 已经超过模型窗口，而这个 agent 没有压缩策略，历史该丢掉了。 */
    data class Overflow(val estimatedTokens: Long, val contextWindowTokens: Long) : CompactionDecision
}

fun decideContextBudget(estimatedTokens: Long, compactAt: Long?, window: Long?): CompactionDecision = when {
    compactAt != null ->
        if (estimatedTokens > compactAt) CompactionDecision.Compact else CompactionDecision.WithinBudget

    window != null && estimatedTokens > window ->
        CompactionDecision.Overflow(estimatedTokens, window)

    else -> CompactionDecision.WithinBudget
}
