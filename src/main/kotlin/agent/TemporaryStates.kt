package ink.chyk.edelweiss.agent

import java.util.concurrent.ConcurrentHashMap

/**
 * agent 在一次运行期间的临时状态，[AgentLoop] 每次从 IDLE 启动时清空。
 *
 * 放进来的是「这次运行结束就不必再记得」的东西，如 `enter_focus` 设的 focus 模式和 `send_message` 各 guard 的单次拦截标记。
 * 下一次运行从空袋子开始，不需要谁在运行结束时逐项清零。
 *
 * key 是普通字符串，写错不会报错、只会读不到，所以每个 key 都应该在用它的那个类里定义成常量。
 * 同一个 step 里的工具是并发执行的，袋子本身要能承受并发读写。
 */
class TemporaryStates {
    // 以后可能会有更多类型的临时状态，先用 Boolean 作为最简单的实现。
    private val values = ConcurrentHashMap<String, Boolean>()

    /** 读一个标记；没写过就是 null。 */
    operator fun get(key: String): Boolean? = values[key]

    operator fun set(key: String, value: Boolean) {
        values[key] = value
    }

    fun clear() {
        values.clear()
    }
}
