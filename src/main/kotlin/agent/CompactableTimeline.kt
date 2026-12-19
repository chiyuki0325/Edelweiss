package ink.chyk.edelweiss.agent

import kotlinx.serialization.json.JsonElement

/** 压缩选切点时的评估项：标明是哪一条记录，以及它让上下文增加或减少的 token 估算。 */
data class TimelineSliceCandidate(
    val cursor: TimelineCursor,
    val estimatedTokens: Long,
)

/** 切点确定后，从一条时间线上截出来准备拿去写摘要的那一段。 */
data class PreparedTimelineSlice(
    val newCursor: TimelineCursor,
    /** 切点（含）之前要拿去压缩的条目，保持时间线原本顺序。 */
    val entries: List<TimelineEntry>,
    /**
     * 截断到 [newCursor] 时需要顺手保存下来的累计状态。
     *
     * 例如聊天时间线在丢掉旧事件后，还要留住当时的群名和成员表，后续新事件进来才能接上；
     * 纯追加的来源（如 step 日志）没有这类状态，传 null。
     */
    val state: JsonElement? = null,
)

/**
 * 一次压缩里一条时间线的只读快照：候选估算和切片都从同一份数据里出。
 *
 * 由 [CompactableTimeline.prepareCompaction] 打开，数据只加载一次；
 * 切点定好之后直接在这份快照上 [slice]，不需要再读一遍来源。
 */
interface CompactionSession {
    /** 本次会话起点之后所有还没压缩的记录及其 token 估算（按游标从早到晚排）。 */
    val candidates: List<TimelineSliceCandidate>

    /**
     * 切出会话起点之后到 [upTo]（含）之间的条目，以及切点那一刻需要保留的状态。
     *
     * 传入 [skipUpTo] 时，游标和累计状态仍推进到 [upTo]，但只返回 `(skipUpTo, upTo]` 之间的条目；
     * 待压缩前缀超过模型物理窗口时，用它跳过最旧的一段历史而不丢失状态连续性。
     */
    fun slice(upTo: TimelineCursor, skipUpTo: TimelineCursor? = null): PreparedTimelineSlice
}

/**
 * 支持上下文压缩的时间线。
 *
 * 实际来源分两种：
 * - 纯追加的记录（如 [StepJournal]、后台任务完成记录）：每条记录各自独立，切点定好后截取 `<= upTo`
 *   的条目并往前挪游标就行，直接用 [AppendOnlyTimeline] 包装。
 * - 需要维护累计状态的事件流（如聊天记录）：按事件游标切分，切点定好后要把这一段事件重新过一遍，
 *   同时交出整理好的条目和切点那一刻的状态快照。
 *
 * 每次压缩先调 [prepareCompaction] 打开一个 [CompactionSession]：候选估算和切片都只是读取数据、准备切片，
 * 不能改动运行中的内存状态；
 * 真正把游标往前挪、或者按检查点重建内存状态，统一在 [applyCheckpoint] 里做。
 */
interface CompactableTimeline : ExternalTimeline {
    /** 存进 `CompactionCheckpoint.cursors` 和 `states` 时用的键名，如 "agent_steps"、"chat_events"。 */
    val key: String

    /**
     * 打开一次压缩的只读会话：从 [after] 之后加载还没压缩的记录。
     *
     * [previousState] 是上一轮检查点里这条时间线的状态（例如聊天的群名和成员表），带状态的来源从它起步。
     */
    suspend fun prepareCompaction(
        after: TimelineCursor?,
        previousState: JsonElement? = null,
    ): CompactionSession

    /** 检查点落盘或冷启动恢复时调用，把内存里的游标和状态同步到这个检查点。 */
    suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?)
}
