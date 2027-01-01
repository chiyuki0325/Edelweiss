package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentScheduler
import ink.chyk.edelweiss.agent.HoldReason
import ink.chyk.edelweiss.agent.ObservationSource
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.WakeSource
import ink.chyk.edelweiss.agent.WakeState
import ink.chyk.edelweiss.config.DebounceConfig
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
        val isMentioned: Boolean = false,
        val isReplied: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
        val eventId: Long? = null,
        val isReplyToOther: Boolean = false,
    ) : ChatTrigger {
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val status = MutableStateFlow<WakeState>(WakeState.Idle)
    override val state: StateFlow<WakeState> get() = status
    private var observed = 0L
    private var pending: ChatTrigger.Message? = null
    private var deadline: Long? = null
    private var lastTyping: Long? = null
    private var timer: Job? = null
    private var offline = false
    private var closed = false

    @Synchronized
    fun onMessage(trigger: ChatTrigger.Message) {
        if (closed || (trigger.eventId != null && trigger.eventId <= observed)) return
        val old = pending
        val merged = trigger.copy(
            isMentioned = trigger.isMentioned || old?.isMentioned == true,
            isReplied = trigger.isReplied || old?.isReplied == true,
            isAssociatedChannelPost = trigger.isAssociatedChannelPost || old?.isAssociatedChannelPost == true,
            isReplyToOther = trigger.isReplyToOther || old?.isReplyToOther == true,
            eventId = listOfNotNull(trigger.eventId, old?.eventId).maxOrNull(),
        )
        pending = merged
        if (deadline == null) deadline = now() + debounce.maxDelayMs
        if (merged.isMentioned || merged.isReplied || merged.isAssociatedChannelPost || status.value is WakeState.Ready) {
            update(WakeState.Ready(listOf(merged)))
        } else if (!offline) waitForTyping(old != null)
    }

    @Synchronized
    fun onTyping(userId: String?) {
        if (closed || userId in debounce.typingExemptUsers) return
        lastTyping = now()
        if (status.value is WakeState.Waiting) waitForTyping(true)
    }

    @Synchronized
    fun observedThrough(eventId: Long) {
        observed = maxOf(observed, eventId)
        val message = pending ?: return
        if (message.eventId != null && message.eventId > observed) return
        pending = null
        update(WakeState.Idle)
    }

    @Synchronized
    internal fun shouldDiscard(): Boolean =
        !closed && pending != null && (deadline?.let { now() < it } == true)

    @Synchronized
    internal fun accepted() {
        deadline = if (pending == null) null else now() + debounce.maxDelayMs
    }

    @Synchronized
    internal fun setOffline(value: Boolean) {
        offline = value
        if (value && status.value is WakeState.Waiting) update(WakeState.Idle)
        if (!value && pending != null && status.value is WakeState.Idle) waitForTyping(true)
    }

    private fun waitForTyping(extend: Boolean) {
        val message = pending ?: return
        val start = now()
        val end = minOf(checkNotNull(deadline), start + if (extend) debounce.typingExtendMs else debounce.initialDelayMs)
        if (end <= start) {
            update(WakeState.Ready(listOf(message)))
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
                else update(WakeState.Ready(listOf(message)))
            }
        }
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
        pending = null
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

    fun onMessage(trigger: ChatTrigger.Message) = chat.onMessage(trigger)
    fun onTyping(userId: String?) = chat.onTyping(userId)

    override fun close() {
        wakeMount.close()
        dataMount?.close()
        control.close()
        chat.close()
    }
}
