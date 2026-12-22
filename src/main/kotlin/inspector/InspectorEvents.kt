package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.chat.ChatSession
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
internal data class InspectorEvent(
    val type: String,
    val chatId: String,
    val agentId: String? = null,
    val instanceId: String? = null,
    val state: AgentState? = null,
    val event: AgentEvent? = null,
    val at: Instant = Clock.System.now(),
)

internal class InspectorEvents {
    private val updates = MutableSharedFlow<InspectorEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val stream = updates.asSharedFlow()

    fun observe(agent: Agent) {
        fun publish(type: String, event: AgentEvent? = null, state: AgentState = agent.state.value) {
            updates.tryEmit(InspectorEvent(type, agent.chatId, agent.id, agent.instanceId, state, event))
        }

        publish("created")
        val unsubscribe = agent.addEventListener { publish("agent", it) }
        val states = agent.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.state.collect { publish("state", state = it) }
        }
        agent.addCloseListener {
            unsubscribe()
            states.cancel()
            publish("removed")
        }
    }

    fun observe(session: ChatSession, scope: CoroutineScope) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.changes.collect { updates.tryEmit(InspectorEvent("timeline", session.chatId)) }
        }
    }
}
