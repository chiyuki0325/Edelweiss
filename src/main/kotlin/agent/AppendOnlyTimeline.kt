package ink.chyk.edelweiss.agent

import kotlinx.serialization.json.JsonElement

/** 追加式时间线的一条：游标就是条目的 `seq`。 */
data class CursorEntry(
    val cursor: TimelineCursor,
    val entry: TimelineEntry,
)

/**
 * 追加式无状态时间线的通用适配器。
 *
 * 候选与条目一一对应，`state` 恒为 null；[StepJournal] 和 [BackgroundTaskManager] 不需要知道压缩的存在，
 * 只需提供“读当前条目”和“推进游标”两个动作。压缩会话把 [read] 的结果留在内存里，切片直接在这份列表上截取。
 */
class AppendOnlyTimeline(
    override val key: String,
    private val read: suspend () -> List<CursorEntry>,
    private val advance: suspend (TimelineCursor) -> Unit,
) : CompactableTimeline {
    override suspend fun currentEntries(): List<TimelineEntry> = read().map { it.entry }

    override suspend fun prepareCompaction(
        after: TimelineCursor?,
        previousState: JsonElement?,
    ): CompactionSession {
        val entries = read().filter { it.cursor.isAfter(after) }
        return object : CompactionSession {
            override val candidates: List<TimelineSliceCandidate> =
                entries.map { TimelineSliceCandidate(it.cursor, TokenEstimator.estimateEntry(it.entry)) }

            override fun slice(upTo: TimelineCursor, skipUpTo: TimelineCursor?): PreparedTimelineSlice =
                PreparedTimelineSlice(
                    newCursor = upTo,
                    entries = entries
                        .filter { it.cursor.isAfter(skipUpTo) && it.cursor <= upTo }
                        .map { it.entry },
                )
        }
    }

    override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) {
        if (cursor != null) advance(cursor)
    }
}

/** agent step 时间线的固定 key。 */
const val AGENT_STEPS_TIMELINE_KEY: String = "agent_steps"

/** 后台任务完成记录时间线的固定 key。 */
const val BACKGROUND_TASKS_TIMELINE_KEY: String = "background_tasks"
