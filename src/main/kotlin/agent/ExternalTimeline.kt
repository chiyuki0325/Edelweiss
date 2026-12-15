package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmMessage
import java.util.PriorityQueue
import kotlin.time.Instant

/**
 * 时间线上的一条记录。
 *
 * [at] 是唯一排序键。外部世界的渲染节点和内部世界的 agent step 都实现这个接口，
 * AgentContext 只按 [at] 归并，不关心条目来自哪一侧。
 *
 * [toMessages] 负责把条目渲染成模型消息。拉链本身不识别任何具体类型；
 * 外部条目的去重、回声过滤也由产出该条目的层（例如 RenderedContextNode）自己完成，
 * 不应在 AgentContext 里按类型分派。
 */
interface TimedEntry {
    val at: Instant

    fun toMessages(): List<LlmMessage>
}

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

/**
 * 把多条各自有序的时间线按 `(时间, 来源下标)` 归并成一条。
 *
 * 每条时间线内部 **必须** 已经按 [TimedEntry.at] 排好；同一时间戳时来源下标小的排在前面。
 * snapshot 把外部时间线排在 journal 之前，因此同一时刻的用户消息会出现在它触发的回复之前。
 */
internal fun mergeTimelines(timelines: List<List<TimedEntry>>): List<TimedEntry> {
    val total = timelines.sumOf { it.size }
    if (total == 0) return emptyList()

    class Head(val timeline: Int, val index: Int, val entry: TimedEntry)

    val queue = PriorityQueue(compareBy<Head> { it.entry.at }.thenBy { it.timeline })
    for ((timelineIndex, entries) in timelines.withIndex()) {
        if (entries.isNotEmpty()) queue += Head(timelineIndex, 0, entries[0])
    }

    val merged = ArrayList<TimedEntry>(total)
    while (queue.isNotEmpty()) {
        val head = queue.remove()
        merged += head.entry
        val nextIndex = head.index + 1
        val entries = timelines[head.timeline]
        if (nextIndex < entries.size) queue += Head(head.timeline, nextIndex, entries[nextIndex])
    }
    return merged
}
