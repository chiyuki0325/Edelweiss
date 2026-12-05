package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmUsage
import java.util.PriorityQueue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 一个 AgentLoop 的上下文组装器。
 *
 * 它把两侧的时间线拉在一起：
 * - 外部世界：IM 消息（Renderer 产出的 RenderedContext）、后台任务结果、子代理回信等。
 *   每个来源直接交出自己**最新**的时间线，没有 `until` 参数；来源可以有很多个，彼此没有主次。
 * - 内部世界：当前 AgentLoop 已经完成的 step journal。
 *
 * 拉链只认 [TimedEntry]：外部时间线和 journal 都是 `List<TimedEntry>`，归并算法不识别任何具体来源类型。
 * 渲染由 [TimedEntry.toMessages] 完成。同一平台消息的重复投递、以及当前 loop 自己发送产生的回声，
 * 由产出 RenderedContextNode 的渲染/投影层按消息 ID 处理，AgentContext 不按具体类型分派。
 *
 * 每次 [snapshot] 先取 step 开始时间，再读时间线，只取 [Snapshot.startedAt] 及之前的条目。
 * 读时间线期间到达的外部消息会落在 [Snapshot.startedAt] 之后，自然进入下一次 snapshot。
 *
 * 不引入「turn」概念：AgentLoop 只决定什么时候从 IDLE 变成 RUNNING；step 是模型调用边界，
 * 一个 RUNNING 期间可以连续跑多个 step，每个 step 结束都可能看到新的外部消息。
 */
class AgentContext(
    val agentId: String,
    /**
     * 外部世界各自提供的时间线。
     *
     * 每次 snapshot 调用一次拿一次最新结果；实现方必须保证返回的列表按 [TimedEntry.at] 非降序，
     * 并且在交出之前已经完成自身去重和回声过滤。
     */
    private val externalTimelines: List<suspend () -> List<TimedEntry>>,
    private val journal: StepJournal,
    private val clock: Clock = Clock.System,
) {
    init {
        require(journal.agentId == agentId) {
            "Journal belongs to ${journal.agentId}, expected $agentId"
        }
    }

    /**
     * 一次 step 开始时的上下文快照。
     *
     * [startedAt] 会作为这次 step 的排序键；[messages] 已经按时间把外部世界和 journal 拉在一起。
     */
    data class Snapshot(
        val startedAt: Instant,
        val system: String,
        val messages: List<LlmMessage>,
    )

    /**
     * 组装当前上下文。
     *
     * 取时间戳和读取时间线必须按这个顺序：先确定 step 开始时间，再读最新时间线。
     * 这样快照里只可能包含开始时间之前的外部消息；模型调用和工具执行期间到达的消息
     * 时间戳更晚，会排在这个 step 之后。
     */
    suspend fun snapshot(): Snapshot {
        journal.restore()
        val startedAt = clock.now()
        val timelines = ArrayList<List<TimedEntry>>(externalTimelines.size + 1)
        for (timeline in externalTimelines) {
            timelines += timeline().filter { it.at <= startedAt }
        }
        timelines += journal.completedSteps()
        return Snapshot(
            startedAt = startedAt,
            system = composeSystemPrompt(),
            messages = render(mergeTimelines(timelines)),
        )
    }

    /** 模型返回后、工具执行前，把 assistant 内容作为 PENDING step 落盘。 */
    suspend fun beginStep(
        snapshot: Snapshot,
        modelName: String,
        assistant: List<LlmOutputContent>,
        usage: LlmUsage,
    ): AgentStep = journal.begin(
        stepStartedAt = snapshot.startedAt,
        modelName = modelName,
        assistant = assistant,
        usage = usage,
    )

    /** 工具执行完，补齐结果并把 step 标记为 COMPLETED。 */
    suspend fun completeStep(
        step: AgentStep,
        toolResults: List<StepEntry.ToolResult>,
    ): AgentStep = journal.complete(step, toolResults, clock.now())

    /** 中断或放弃当前 step；已有记录会标成 ABORTED。 */
    suspend fun abortStep(step: AgentStep) {
        journal.abort(step, clock.now())
    }

    /**
     * 任意多条有序时间线的一次归并，复杂度 O(总条目数 × log 来源数)。
     *
     * 用一个小根堆保存每条时间线当前的游标，每次取 `at` 最小的条目。
     * 同 Instant 时来源下标小的排在前面，所以调用方把外部时间线放在前面、
     * journal 放在最后，就能保证用户消息出现在它触发的 assistant 回复之前。
     */
    private fun mergeTimelines(timelines: List<List<TimedEntry>>): List<TimedEntry> {
        val total = timelines.sumOf { it.size }
        if (total == 0) return emptyList()

        class Cursor(val timeline: Int, val index: Int, val entry: TimedEntry)

        val queue = PriorityQueue(
            compareBy<Cursor> { it.entry.at }.thenBy { it.timeline },
        )
        for ((timelineIndex, entries) in timelines.withIndex()) {
            if (entries.isNotEmpty()) {
                queue += Cursor(timelineIndex, 0, entries[0])
            }
        }

        val merged = ArrayList<TimedEntry>(total)
        while (queue.isNotEmpty()) {
            val cursor = queue.remove()
            merged += cursor.entry
            val nextIndex = cursor.index + 1
            val entries = timelines[cursor.timeline]
            if (nextIndex < entries.size) {
                queue += Cursor(cursor.timeline, nextIndex, entries[nextIndex])
            }
        }
        return merged
    }

    /**
     * 把拉好的时间线渲染成模型消息。
     *
     * 同一 Instant 时外部条目排在 step 前面，因为 snapshot 把外部时间线放在 journal 之前。
     * 连续的外部条目折叠成一条 user message。
     */
    private fun render(entries: List<TimedEntry>): List<LlmMessage> {
        val messages = ArrayList<LlmMessage>()
        val userContent = ArrayList<LlmInputContent>()

        fun flushUser() {
            if (userContent.isEmpty()) return
            messages += LlmMessage.User(userContent.toList())
            userContent.clear()
        }

        for (entry in entries) {
            for (message in entry.toMessages()) {
                when (message) {
                    is LlmMessage.User -> userContent += message.content
                    else -> {
                        flushUser()
                        messages += message
                    }
                }
            }
        }
        flushUser()
        return messages
    }

    /**
     * TODO: 目前先写死。之后要从 chat 配置、当前时间、工具能力和外部世界标题合成，
     * 并且可能需要和 compaction 的 summary 保持一致。
     */
    private fun composeSystemPrompt(): String = DEFAULT_SYSTEM_PROMPT

    private companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are Edelweiss, an assistant participating in a chat. " +
                    "Use the available tools when they are necessary."
    }
}
