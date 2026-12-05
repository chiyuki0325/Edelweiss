package ink.chyk.edelweiss.agent

import java.util.concurrent.ConcurrentHashMap

/**
 * Spring 中统一持有所有 AgentLoop 的注册表。
 *
 * loop 对象长期存在：同一个聊天始终使用同一个聊天 loop，同一张图片也始终落回父 loop 下
 * 同一个图片识别 loop，任务之间只切换 [AgentLoop.state]。
 *
 * 注册表只负责保存和查找，不参与创建或调度判断。创建 loop 需要 AgentContext、LlmApi 和工具，
 * 由能拿到这些依赖的一方创建后注册进来；调度器构造时已经拿到自己的 loop，不需要按 chat 来查。
 */
class AgentRegistry {
    private val loops = ConcurrentHashMap<String, AgentLoop>()

    val all: Collection<AgentLoop> get() = loops.values

    fun register(loop: AgentLoop): AgentLoop {
        loops[loop.id] = loop
        return loop
    }

    fun find(id: String): AgentLoop? = loops[id]
}
