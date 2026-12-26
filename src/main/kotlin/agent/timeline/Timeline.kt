package ink.chyk.edelweiss.agent.timeline

import ink.chyk.edelweiss.llm.LlmMessage
import java.util.PriorityQueue
import kotlinx.serialization.json.JsonObject

typealias WorkMetadataRenderer = (JsonObject) -> String

/**
 * 时间线上的一条记录。
 *
 * [seq] 是唯一排序键，来自 [Sequencer]。外部世界的渲染节点和内部世界的 agent step 都实现这个接口，
 * AgentContext 只按 [seq] 归并，不关心条目来自哪一侧。
 *
 * [toMessages] 负责把条目渲染成模型消息。拉链本身不识别任何具体类型；
 * 外部条目的去重、回声过滤也由产出该条目的层自己完成，
 * 不应在 AgentContext 里按类型分派。
 */
interface TimelineEntry {
    val seq: Long

    fun toMessages(renderMetadata: WorkMetadataRenderer = { "" }): List<LlmMessage>
}

/** 内存中的有序历史。快照持有的列表和条目不会随后续写入改变。 */
interface Timeline {
    fun entries(): List<TimelineEntry>

    /** 仅释放内存中已经被摘要替代的前缀。 */
    fun compact(cutoffSeq: Long)
}

class RecordTimeline<E : TimelineEntry> : Timeline {
    private val records = ArrayList<E>()

    fun append(entry: E) {
        records.add(entry)
    }

    fun restore(entries: List<E>) {
        records.clear()
        records.addAll(entries)
    }

    override fun entries(): List<E> = records.toList()

    override fun compact(cutoffSeq: Long) {
        records.removeAll { it.seq <= cutoffSeq }
    }
}

/** 按全局序号归并各自有序的时间线。 */
internal fun mergeTimelines(timelines: List<List<TimelineEntry>>): List<TimelineEntry> {
    val total = timelines.sumOf { it.size }
    if (total == 0) return emptyList()

    class Head(val timeline: Int, val index: Int, val entry: TimelineEntry)

    val queue = PriorityQueue(compareBy<Head> { it.entry.seq }.thenBy { it.timeline })
    for ((timelineIndex, entries) in timelines.withIndex()) {
        if (entries.isNotEmpty()) queue += Head(timelineIndex, 0, entries[0])
    }

    val merged = ArrayList<TimelineEntry>(total)
    while (queue.isNotEmpty()) {
        val head = queue.remove()
        merged += head.entry
        val nextIndex = head.index + 1
        val entries = timelines[head.timeline]
        if (nextIndex < entries.size) queue += Head(head.timeline, nextIndex, entries[nextIndex])
    }
    return merged
}
