package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent

/**
 * 一个聊天的投影器，ChatEvent 逐条累积进来，snapshot() 给出当前状态的快照。
 *
 * 一个聊天在启动恢复和运行期写入时使用同一种投影器实现，由 ChatSession 按 projectionEnabled 选择。
 * 两种实现产出的节点类型相同，下游只按 ContextNode 分派，不需要知道当前是哪种实现。
 */
internal interface Projector {
    fun accept(event: ChatEvent, seq: Long)
    fun snapshot(): IntermediateContext

    /**
     * 当前节点数量。
     *
     * 压缩候选估算会在逐条 `accept` 前后读取它来划分每条事件新增的节点区间，
     * 避免为每条事件都调用 [snapshot] 拷贝一次节点列表。
     */
    val nodeCount: Int
}
