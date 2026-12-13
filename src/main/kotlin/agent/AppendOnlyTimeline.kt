package ink.chyk.edelweiss.agent

import kotlinx.serialization.json.JsonElement

/** 追加式时间线的一条：游标固定为 `(at, id)`。 */
data class CursorEntry(
    val cursor: TimelineCursor,
    val entry: TimedEntry,
)

/**
 * 追加式无状态时间线的通用适配器。
 *
 * 候选与条目一一对应，`state` 恒为 null；[StepJournal] 和 [BackgroundTaskManager] 不需要知道
 * 压缩的存在，只需提供“读当前条目”和“推进游标”两个动作。
 */
class AppendOnlyTimeline(
    override val key: String,
    private val read: suspend () -> List<CursorEntry>,
    private val advance: suspend (TimelineCursor) -> Unit,
) : CompactableTimeline {
    override suspend fun currentEntries(): List<TimedEntry> = read().map { it.entry }

    override suspend fun listCandidates(
        after: TimelineCursor?,
        previousState: JsonElement?,
    ): List<TimelineSliceCandidate> = read()
        .filter { it.cursor.isAfter(after) }
        .map { TimelineSliceCandidate(it.cursor, TokenEstimator.estimateEntry(it.entry)) }

    override suspend fun prepareSlice(
        after: TimelineCursor?,
        upTo: TimelineCursor,
        previousState: JsonElement?,
    ): PreparedTimelineSlice {
        val slice = read().filter { it.cursor.isAfter(after) && it.cursor <= upTo }
        return PreparedTimelineSlice(newCursor = upTo, entries = slice.map { it.entry })
    }

    override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) {
        if (cursor != null) advance(cursor)
    }
}

/** agent step 时间线的固定 key。 */
const val AGENT_STEPS_TIMELINE_KEY: String = "agent_steps"

/** 后台任务完成记录时间线的固定 key。 */
const val BACKGROUND_TASKS_TIMELINE_KEY: String = "background_tasks"
