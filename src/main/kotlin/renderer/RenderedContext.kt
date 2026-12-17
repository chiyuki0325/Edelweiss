package ink.chyk.edelweiss.renderer

import ink.chyk.edelweiss.agent.TimelineEntry
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import kotlin.time.Instant

/**
 * 一个聊天在渲染层交出的外部世界时间线。
 *
 * 节点保持投影器快照里的原始顺序；[RenderedContextNode.seq] 取产生它的事件的序号，AgentContext 按它
 * 和 step journal 归并。chatTitle 暂时只随结果传下去，留给系统提示词合成时使用。
 */
data class RenderedContext(
    val chatTitle: String?,
    val nodes: List<RenderedContextNode>,
)

/**
 * 一个 ContextNode 渲染后的模型内容。
 *
 * 第一项通常是 `<message>` 或 `<event>` 的 XML 文本；带缩略图的附件会追加 image 内容。
 * [toMessages] 把它包成一条 user message，连续的外部节点由 AgentContext 折叠成一条。
 */
data class RenderedContextNode(
    override val seq: Long,
    val content: List<LlmInputContent>,
) : TimelineEntry {
    override fun toMessages(): List<LlmMessage> = listOf(LlmMessage.User(content))
}
