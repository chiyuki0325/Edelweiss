package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent

/**
 * 一个聊天的投影器，ChatEvent 逐条累积进来，snapshot() 给出当前状态的快照。
 *
 * 一个聊天在启动恢复和运行期写入时使用同一种投影器实现，由 ChatSession 按 projectionEnabled 选择。
 * 两种实现产出的节点类型相同，下游只按 ContextNode 分派，不需要知道当前是哪种实现。
 */
internal interface Projector {
    /** 把事件折叠进当前投影，返回本次创建或改写的节点，供压缩候选按事件归因 token。 */
    fun accept(event: ChatEvent, seq: Long): List<NodeWrite>
    fun snapshot(): IntermediateContext
}

/** 一次 `accept` 创建或改写的节点；[index] 是节点在投影器节点列表里的下标。 */
internal data class NodeWrite(
    val index: Int,
    val node: ContextNode,
)
