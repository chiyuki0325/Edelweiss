package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatEvent

/**
 * 一个聊天的投影器，ChatEvent 逐条累积进来，snapshot() 给出当前状态的快照。
 *
 * 一个聊天在启动恢复和运行期写入时使用同一种投影器实现，由 ChatSession 按 projectionEnabled 选择。
 * 两种实现产出的节点类型相同，下游只按 ContextNode 分派，不需要知道当前是哪种实现。
 */
internal interface Projector {
    fun accept(event: ChatEvent)
    fun snapshot(): IntermediateContext
}
