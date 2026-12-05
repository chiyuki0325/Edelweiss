package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmMessage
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
