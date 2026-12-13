package ink.chyk.edelweiss.agent

import kotlinx.serialization.json.JsonElement

/**
 * 外部交给 [AgentContext] 的一条时间线。
 *
 * 像 agent step、后台任务、聊天记录这些长期来源都会实现这个接口；
 * 一次性的临时来源（如媒体识图）直接用 `ExternalTimeline { ... }` 传一个 lambda 即可。
 */
fun interface ExternalTimeline {
    /** 当前要拼进上下文的条目，需要按 [TimedEntry.at] 从早到晚排好。 */
    suspend fun currentEntries(): List<TimedEntry>
}

/** 压缩选切点时的评估项：标明是哪一条记录，以及它按当前格式发给模型时大概占多少 token。 */
data class TimelineSliceCandidate(
    val cursor: TimelineCursor,
    val estimatedTokens: Long,
)

/** 切点确定后，从一条时间线上截出来准备拿去写摘要的那一段。 */
data class PreparedTimelineSlice(
    val newCursor: TimelineCursor,
    /** 切点（含）之前要拿去压缩的条目，保持时间线原本顺序。 */
    val entries: List<TimedEntry>,
    /**
     * 截断到 [newCursor] 时需要顺手保存下来的累计状态。
     *
     * 例如聊天时间线在丢掉旧事件后，还要留住当时的群名和成员表，后续新事件进来才能接上；
     * 纯追加的来源（如 step 日志）没有这类状态，传 null。
     */
    val state: JsonElement? = null,
)

/**
 * 支持上下文压缩的时间线。
 *
 * 实际来源分两种：
 * - 纯追加的记录（如 [StepJournal]、后台任务完成记录）：每条记录各自独立，切点定好后截取 `<= upTo`
 *   的条目并往前挪游标就行，直接用 [AppendOnlyTimeline] 包装。
 * - 需要维护累计状态的事件流（如聊天记录）：按事件游标切分，切点定好后要把这一段事件重新过一遍，
 *   同时交出整理好的条目和切点那一刻的状态快照。
 *
 * [listCandidates] 和 [prepareSlice] 只是读取数据、准备切片，不能改动运行中的内存状态；
 * 真正把游标往前挪、或者按检查点重建内存状态，统一在 [applyCheckpoint] 里做。
 */
interface CompactableTimeline : ExternalTimeline {
    /** 存进 `CompactionCheckpoint.cursors` 和 `states` 时用的键名，如 "agent_steps"、"chat_events"。 */
    val key: String

    /** 列出 [after] 之后所有还没压缩的记录及其 token 估算（按游标从早到晚排）。 */
    suspend fun listCandidates(
        after: TimelineCursor?,
        previousState: JsonElement? = null,
    ): List<TimelineSliceCandidate>

    /** 切点定好后，切出 [after] 之后到 [upTo]（含）之间的条目，以及切点那一刻需要保留的状态。 */
    suspend fun prepareSlice(
        after: TimelineCursor?,
        upTo: TimelineCursor,
        previousState: JsonElement?,
    ): PreparedTimelineSlice

    /** 检查点落盘或冷启动恢复时调用，把内存里的游标和状态同步到这个检查点。 */
    suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?)
}
