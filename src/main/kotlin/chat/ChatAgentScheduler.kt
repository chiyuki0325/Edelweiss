package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentScheduler
import ink.chyk.edelweiss.agent.HoldReason
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.WakeSource
import ink.chyk.edelweiss.agent.WakeState
import ink.chyk.edelweiss.config.DebounceConfig
import java.util.TreeMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface ChatTrigger : RunTrigger {
    /** 收到新消息：被 @、被回复、关联频道帖，或普通发言攒够了一批。 */
    data class Message(
        val eventId: Long,
        val isMentioned: Boolean = false,
        val isReplied: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
        val isReplyToOther: Boolean = false,
    ) : ChatTrigger {
        internal val immediate get() = isMentioned || isReplied || isAssociatedChannelPost

        override fun toTriggerJson() = buildJsonObject {
            put("eventId", eventId)
            put("kind", "message")
            put("isMentioned", isMentioned)
            put("isReplied", isReplied)
            put("isReplyToOther", isReplyToOther)
            put("isAssociatedChannelPost", isAssociatedChannelPost)
        }
    }
}

/** 普通消息在防抖结束后就绪。等待和模型推理并行，观察事务提交后才收掉对应消息。 */
class ChatWakeSource(
    private val debounce: DebounceConfig = DebounceConfig(),
    private val onDebounceStateChange: (Boolean) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) : WakeSource, AutoCloseable {
    private data class Pending(
        val trigger: ChatTrigger.Message,
        val messageRowId: Long?,
        val invalidatesOutput: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val status = MutableStateFlow<WakeState>(WakeState.Idle)
    override val state: StateFlow<WakeState> get() = status
    private var committedCursor = 0L
    private val pending = TreeMap<Long, Pending>()
    private var debounced = false
    private var deadline: Long? = null
    private var lastTyping: Long? = null
    private var timer: Job? = null
    private var offline = false
    private var closed = false

    @Synchronized
    fun onMessage(trigger: ChatTrigger.Message, messageRowId: Long? = null): Boolean {
        if (closed || trigger.eventId <= committedCursor) return false
        if (trigger.eventId in pending) return false
        val arrived = now()
        val until = deadline ?: (arrived + debounce.maxDelayMs).also { deadline = it }
        // 按消息到达时的防抖上限判定，模型返回得晚也不会让过时的输出重新生效。
        pending[trigger.eventId] = Pending(trigger, messageRowId, trigger.immediate || arrived < until)
        if (!offline || trigger.immediate || status.value is WakeState.Ready) refresh(extend = pending.size > 1)
        return true
    }

    private fun reason(): ChatTrigger.Message = ChatTrigger.Message(
        eventId = pending.lastKey(),
        isMentioned = pending.values.any { it.trigger.isMentioned },
        isReplied = pending.values.any { it.trigger.isReplied },
        isAssociatedChannelPost = pending.values.any { it.trigger.isAssociatedChannelPost },
        isReplyToOther = pending.values.any { it.trigger.isReplyToOther },
    )

    private fun refresh(extend: Boolean) {
        if (pending.isEmpty()) {
            debounced = false
            update(WakeState.Idle)
            return
        }
        val message = reason()
        when {
            debounced || message.immediate ->
                update(WakeState.Ready(listOf(message)))
            offline -> update(WakeState.Idle)
            else -> waitForTyping(extend, message)
        }
    }

    @Synchronized
    internal fun onEdit(messageRowId: Long) {
        val waiting = status.value as? WakeState.Waiting ?: return
        if (pending.values.none { it.messageRowId == messageRowId }) return
        val extended = minOf(checkNotNull(deadline), now() + debounce.typingExtendMs)
        if (extended <= checkNotNull(waiting.untilMs)) return
        waitForTyping(extend = true)
    }

    @Synchronized
    fun onTyping(userId: String?) {
        if (closed || userId in debounce.typingExemptUsers) return
        lastTyping = now()
        if (status.value is WakeState.Waiting) waitForTyping(true)
    }

    @Synchronized
    fun observedThrough(eventId: Long) {
        if (eventId <= committedCursor) return
        committedCursor = eventId
        val covered = pending.headMap(eventId, true)
        if (covered.isEmpty()) return
        covered.clear()
        // 部分观察只改变剩余通知的内容，不能推迟正在进行的防抖。
        val waiting = status.value as? WakeState.Waiting
        if (waiting != null && pending.isNotEmpty()) {
            status.value = waiting.copy(reasons = listOf(reason()))
        } else refresh(extend = false)
    }

    @Synchronized
    internal fun tryAcceptOutput(discardable: Boolean): Boolean {
        if (discardable && pending.values.any { it.invalidatesOutput }) return false
        deadline = if (pending.isEmpty()) null else now() + debounce.maxDelayMs
        return true
    }

    @Synchronized
    internal fun setOffline(value: Boolean) {
        offline = value
        if (value && status.value is WakeState.Waiting) update(WakeState.Idle)
        if (!value && pending.isNotEmpty() && status.value is WakeState.Idle) waitForTyping(true)
    }

    private fun waitForTyping(extend: Boolean, message: ChatTrigger.Message = reason()) {
        val start = now()
        val end = minOf(checkNotNull(deadline), start + if (extend) debounce.typingExtendMs else debounce.initialDelayMs)
        if (end <= start) {
            finishDebounce()
            return
        }
        val waiting = WakeState.Waiting(listOf(message), start, end)
        update(waiting)
        timer = scope.launch {
            delay(end - start)
            synchronized(this@ChatWakeSource) {
                if (timer !== coroutineContext[Job]) return@synchronized
                val time = now()
                val typing = lastTyping?.let { time - it in 0 until 6000L } == true
                if (typing && time < checkNotNull(deadline)) waitForTyping(true)
                else finishDebounce()
            }
        }
    }

    private fun finishDebounce() {
        debounced = true
        update(WakeState.Ready(listOf(reason())))
    }

    private fun update(next: WakeState) {
        timer?.cancel()
        timer = null
        val wasWaiting = status.value is WakeState.Waiting
        status.value = next
        if (wasWaiting != (next is WakeState.Waiting)) onDebounceStateChange(!wasWaiting)
    }

    @Synchronized
    override fun close() {
        closed = true
        pending.clear()
        update(WakeState.Idle)
        scope.cancel()
    }
}

class ChatAgentScheduler(
    private val agent: Agent,
    val chat: ChatWakeSource = ChatWakeSource(),
    val observation: ObservationSource? = null,
) : AutoCloseable {
    private val dataMount = observation?.let { agent.mountObservation("chat", it) }
    val control = AgentScheduler(agent)
    private val wakeMount = control.mountWakeSource("chat", chat)

    internal fun chatActive() = control.mounted("chat", chat) &&
        (observation == null || agent.observing("chat", observation))

    @Serializable
    internal data class DebounceWindow(val startMs: Long, val endMs: Long)

    internal data class ChatSnapshot(
        val scheduler: AgentScheduler.Snapshot,
        val debounceWindow: DebounceWindow?,
    )

    internal val runTriggers get() = control.changes.value.runTriggers
    internal val debounceWindow: DebounceWindow? get() {
        if (!control.mounted("chat", chat)) return null
        val waiting = chat.state.value as? WakeState.Waiting ?: return null
        return DebounceWindow(waiting.sinceMs, waiting.untilMs ?: return null)
    }
    internal val changes = combine(control.changes, chat.state) { _, _ -> chatSnapshot() }
    internal fun chatSnapshot() = ChatSnapshot(control.snapshot(), debounceWindow)

    val isOffline get() = control.isHeld(HoldReason.OFFLINE)

    fun goOffline() {
        control.hold(HoldReason.OFFLINE)
        chat.setOffline(true)
        if (runTriggers.any { it is ChatTrigger.Message }) agent.interrupt()
    }

    fun goOnline() {
        chat.setOffline(false)
        control.release(HoldReason.OFFLINE)
    }

    fun onMessage(trigger: ChatTrigger.Message, messageRowId: Long? = null) = chat.onMessage(trigger, messageRowId)
    internal fun onEdit(messageRowId: Long) = chat.onEdit(messageRowId)
    fun onTyping(userId: String?) = chat.onTyping(userId)

    override fun close() {
        wakeMount.close()
        dataMount?.close()
        control.close()
        chat.close()
    }
}
