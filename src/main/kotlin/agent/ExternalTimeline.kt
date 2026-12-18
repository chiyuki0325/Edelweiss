package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmMessage
import java.util.PriorityQueue

/**
 * 时间线上的一条记录。
 *
 * [seq] 是唯一排序键，来自 [Sequencer]。外部世界的渲染节点和内部世界的 agent step 都实现这个接口，
 * AgentContext 只按 [seq] 归并，不关心条目来自哪一侧。
 *
 * [toMessages] 负责把条目渲染成模型消息。拉链本身不识别任何具体类型；
 * 外部条目的去重、回声过滤也由产出该条目的层（例如 RenderedContextNode）自己完成，
 * 不应在 AgentContext 里按类型分派。
 */
interface TimelineEntry {
    val seq: Long

    fun toMessages(): List<LlmMessage>
}

/**
 * 外部交给 [AgentContext] 的一条时间线。
 *
 * 像 agent step、后台任务、聊天记录这些长期来源都会实现这个接口；
 * 一次性的临时来源（如媒体识图）直接用 `ExternalTimeline { ... }` 传一个 lambda 即可。
 */
fun interface ExternalTimeline {
    /** 当前要拼进上下文的条目，需要按 [TimelineEntry.seq] 从小到大排好。 */
    suspend fun currentEntries(): List<TimelineEntry>

    /**
     * 在本次快照占号与读取期间持有的同步栅栏。
     *
     * 默认直接执行 [block]。会原地改写旧节点的来源（如聊天投影）覆盖它，
     * 保证快照读取投影器时没有写入或投影器切换。
     */
    suspend fun <T> withSnapshotBarrier(block: suspend () -> T): T = block()

    /**
     * 本次快照在 [withSnapshotBarrier] 内实际可见的最大序号（闭区间），供调度器判定外部事件是否已被读到。
     *
     * 默认返回 `snapshotSeq - 1`（直读存储的时间线在占号前落盘的条目都已可见）。
     * 有异步队列延迟的内存投影（如聊天投影）覆盖它，返回栅栏内已应用到的最大序号。
     */
    suspend fun visibleWatermark(snapshotSeq: Long): Long = snapshotSeq - 1
}

/**
 * 把多条各自有序的时间线按 `(seq, 来源下标)` 归并成一条。
 *
 * 每条时间线内部 **必须** 已经按 [TimelineEntry.seq] 排好。同一条聊天事件渲染出的多个节点共用一个
 * `seq`，它们在同一条时间线内保持原顺序；跨时间线的 `seq` 由全局时钟分配，互不相同。
 */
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
