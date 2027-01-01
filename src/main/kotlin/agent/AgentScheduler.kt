package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.events.RuntimeEventArrived
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.withLock
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

//region 触发原因

/**
 * 一次运行的触发原因。
 *
 * 开放接口而不是 `sealed`：各业务层（聊天、子代理信箱、定时任务）在自己的包里定义子类型，
 * [AgentScheduler] 只搬运，不解释它们的含义。
 */
interface RunTrigger {
    val metadata: JsonObject get() = EMPTY_METADATA

    fun toTriggerJson(): JsonObject
}

/** 后台任务结束，结果已落库，需要 agent 醒来看一眼。 */
data class BackgroundTaskCompleted(
    val taskId: Long,
    override val metadata: JsonObject = EMPTY_METADATA,
) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        if (metadata.isNotEmpty()) put("metadata", metadata)
        put("kind", "taskCompleted")
        put("taskId", taskId)
    }
}

/**
 * 阻断调度器拉起新运行的原因。
 *
 * 会叠着用的原因定义在这里而不是业务包里：调度器的状态由各业务共享。
 */
enum class HoldReason {
    /** 离线模式：不拉起任何运行，消息照常归档。 */
    OFFLINE,
}

internal data class ToolContinuation(val name: String, val callId: String) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        put("kind", "tool")
        put("name", name)
        put("callId", callId)
    }
}

//endregion

sealed interface WakeState {
    data object Idle : WakeState
    data class Waiting(val reasons: List<RunTrigger>, val sinceMs: Long, val untilMs: Long?) : WakeState
    data class Ready(val reasons: List<RunTrigger>) : WakeState {
        init { require(reasons.isNotEmpty()) }
    }
}

interface WakeSource {
    val state: StateFlow<WakeState>
}

/** 在空闲时启动，也在步末汇总下一步的原因。等待时间和唤醒条件由来源维护。 */
class AgentScheduler(
    private val agent: Agent,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : AutoCloseable {
    private class Mount(val source: WakeSource?) {
        var pending: WakeState = WakeState.Idle
        val state: WakeState get() = source?.state?.value ?: pending
        var scheduled: WakeState.Ready? = null
        var job: Job? = null
    }

    internal data class Snapshot(
        val holds: Set<HoldReason> = emptySet(),
        val runTriggers: List<RunTrigger> = emptyList(),
        val stepTriggers: List<RunTrigger> = emptyList(),
        val pending: List<RunTrigger> = emptyList(),
        val sources: Map<String, WakeState> = emptyMap(),
    )

    private val lock = ReentrantLock()
    private val mounts = linkedMapOf<String, Mount>()
    private val holds = mutableSetOf<HoldReason>()
    private val direct = mutableListOf<RunTrigger>()
    private var runReasons = emptyList<RunTrigger>()
    private var stepReasons = emptyList<RunTrigger>()
    private var closed = false
    private val snapshots = MutableStateFlow(Snapshot())
    internal val changes: StateFlow<Snapshot> get() = snapshots
    internal fun snapshot() = lock.withLock { current() }

    private val removeListener = agent.addEventListener { event ->
        if (event is AgentEvent.RunEnded) lock.withLock {
            runReasons = emptyList()
            stepReasons = emptyList()
            evaluate()
        }
    }
    private var removeClose: (() -> Unit)? = null

    init {
        mountWakeSource("background", agent.backgroundTaskCompletions) { BackgroundTaskCompleted(it.id, it.metadata) }
        mountWakeSource("runtime", agent.runtimeEvents) { RuntimeEventArrived(it.id, it.type, it.metadata) }
        mountWakeSource("mailbox", agent.arrivals) { AgentMessageArrived(it.id, it.metadata) }
        removeClose = agent.addCloseListener { close() }
    }

    //region 挂载与阻断

    fun mountWakeSource(name: String, source: WakeSource): AutoCloseable =
        mount(name, Mount(source)) { mount ->
            source.state.collect {
                lock.withLock { if (mounts[name] === mount) evaluate() }
            }
        }

    /** 已落盘的一次性通知按来源攒批。卸载时连同该来源尚未派发的通知一起移除。 */
    fun <T> mountWakeSource(name: String, flow: Flow<T>, toReason: (T) -> RunTrigger): AutoCloseable =
        mount(name, Mount(null)) { mount ->
            flow.collect { value ->
                val reason = toReason(value)
                lock.withLock {
                    if (mounts[name] !== mount) return@withLock
                    val previous = (mount.pending as? WakeState.Ready)?.reasons.orEmpty()
                    mount.pending = WakeState.Ready(previous + reason)
                    evaluate()
                }
            }
        }

    private fun mount(name: String, mount: Mount, collect: suspend (Mount) -> Unit): AutoCloseable = lock.withLock {
        check(!closed)
        require(name.isNotBlank() && name !in mounts) { "Invalid or duplicate wake source: $name" }
        mounts[name] = mount
        mount.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { collect(mount) }
        publish()
        AutoCloseable { lock.withLock { if (mounts[name] === mount) unmountWakeSource(name) } }
    }

    internal fun mounted(name: String, source: WakeSource) = lock.withLock { mounts[name]?.source === source }

    fun unmountWakeSource(name: String): Boolean = lock.withLock {
        val removed = mounts.remove(name) ?: return false
        removed.job?.cancel()
        publish()
        true
    }

    fun hold(reason: HoldReason) = lock.withLock {
        if (!closed && holds.add(reason)) publish()
    }

    fun release(reason: HoldReason) = lock.withLock {
        if (!closed && holds.remove(reason)) evaluate()
    }

    fun isHeld(reason: HoldReason) = lock.withLock { reason in holds }

    fun requestRun(reason: RunTrigger) = lock.withLock {
        if (!closed) {
            direct.add(reason)
            evaluate()
        }
    }

    fun wake(reason: RunTrigger) = requestRun(reason)

    //endregion

    //region 调度

    /** 同一个 Ready 只派发一次。来源可以独立于观察挂载，持续 Ready 时不能空转。 */
    private fun ready(): Map<Mount, WakeState.Ready> = buildMap {
        for (mount in mounts.values) {
            val state = mount.state
            if (state !is WakeState.Ready) mount.scheduled = null
            else if (state !== mount.scheduled) put(mount, state)
        }
    }

    private fun current() = Snapshot(
        holds.toSet(), runReasons, stepReasons,
        direct + ready().values.flatMap { it.reasons },
        mounts.mapValues { it.value.state },
    )

    private fun publish() {
        snapshots.value = current()
    }

    private fun dispatched(available: Map<Mount, WakeState.Ready>) {
        direct.clear()
        available.forEach { (mount, state) ->
            if (mount.source == null) mount.pending = WakeState.Idle
            else mount.scheduled = state
        }
    }

    private fun evaluate() {
        if (closed) return
        if (holds.isEmpty() && runReasons.isEmpty() && agent.state.value == AgentState.IDLE) {
            val available = ready()
            val reasons = direct + available.values.flatMap { it.reasons }
            if (reasons.isNotEmpty() && agent.start(reasons, ::nextStep)) {
                dispatched(available)
                runReasons = reasons
                stepReasons = reasons
            }
        }
        publish()
    }

    private fun nextStep(continuations: List<RunTrigger>): List<RunTrigger> = lock.withLock {
        if (closed || agent.isClosing) return continuations
        val available = if (holds.isEmpty()) ready() else emptyMap()
        val reasons = if (holds.isEmpty()) continuations + direct + available.values.flatMap { it.reasons } else continuations
        if (reasons.isNotEmpty()) {
            if (holds.isEmpty()) dispatched(available)
            stepReasons = reasons
            publish()
        }
        reasons
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            removeListener()
            removeClose?.invoke()
            mounts.clear()
            direct.clear()
            snapshots.value = Snapshot()
        }
        scope.cancel()
    }

    //endregion
}
