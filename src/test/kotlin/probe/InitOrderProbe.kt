package probe

import java.util.concurrent.CopyOnWriteArrayList

// 复刻 AgentScheduler 的结构：闭包属性在 later-field 之前初始化，
// init 里同步（UNDISPATCHED 等价物）触发一次回调。
open class Base {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private var runInFlight = false
    private var closed = false

    // 与 AgentScheduler.removeEventListener 同形：初始化器闭包引用 onRunEnd
    private val bridge: () -> Unit = listener@{ onRunEnd() }

    init {
        listeners += bridge
        // 模拟 wakeOn(UNDISPATCHED) 在 init 内同步收流元素
        listeners.toList().forEach { it() }
    }

    fun fire() = listeners.toList().forEach { it() }

    private fun onRunEnd() {
        println("onRunEnd sees runInFlight=$runInFlight closed=$closed")
    }

    open class Child : Base()
    fun isClosed() = closed
}

fun main() {
    Base()
    val c = Base.Child()
}
