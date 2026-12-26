package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.persistence.AgentError
import ink.chyk.edelweiss.chat.ChatAgentScheduler
import ink.chyk.edelweiss.chat.ChatSession
import ink.chyk.edelweiss.chat.timeline.ChatMutation
import ink.chyk.edelweiss.llm.persistence.RequestRecord
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal data class InspectorEvent(
    val type: String,
    val chatId: String,
    val agentId: String? = null,
    val instanceId: String? = null,
    val state: AgentState? = null,
    val event: AgentEvent? = null,
    val parentId: String? = null,
    val mutation: ChatMutation? = null,
    val scheduler: ChatAgentScheduler.ChatSnapshot? = null,
    val request: RequestRecord? = null,
    val issue: AgentError? = null,
    val at: Instant = Clock.System.now(),
) {
    fun toJson(detailed: Boolean, records: JsonObject? = null) = buildJsonObject {
        put("type", type)
        put("chatId", chatId)
        put("agentId", agentId)
        put("instanceId", instanceId)
        put("state", state?.name)
        put("at", at.toString())
        if (records != null) put("records", records)
        if (detailed && type == "records") putJsonObject("records") {
            if (request != null) put("requests", json(listOf(request)))
            if (issue != null) put("errors", json(listOf(issue)))
        }
        if (type == "created") put("parentId", parentId)
        put("event", when {
            event != null -> event.toJson(detailed)
            detailed && mutation != null -> buildJsonObject {
                put("type", "chatUpdated")
                put("mutation", json(mutation))
            }
            detailed && scheduler != null -> buildJsonObject {
                put("type", "schedulerChanged")
                put("scheduler", scheduler.toJson())
            }
            else -> JsonNull
        })
    }
}

internal class InspectorEvents(private val app: EdelweissApp) {
    val modelChanges = MutableStateFlow(0L)

    fun modelChanged(request: RequestRecord?) {
        modelChanges.update { it + 1 }
        request?.agentId?.let { records(it, request = request) }
    }

    fun issueRecorded(agentId: String, issue: AgentError) = records(agentId, issue = issue)

    private fun records(agentId: String, request: RequestRecord? = null, issue: AgentError? = null) {
        if (connections.isEmpty()) return
        val agent = app.agentRegistry.find(agentId) ?: return
        if (request != null && request.chatId != agent.chatId) return
        val update = InspectorEvent("records", agent.chatId, agent.id, agent.instanceId, request = request, issue = issue)
        for (connection in connections) connection.publish(update)
    }

    private val connections = CopyOnWriteArrayList<InspectorConnection>()

    private val activities = ConcurrentHashMap<String, AgentActivity>()
    private val activityChanged = Channel<Unit>(Channel.CONFLATED)

    fun observeActivity(scope: CoroutineScope) {
        scope.launch {
            for (ignored in activityChanged) {
                if (connections.isEmpty()) continue
                val previews = activities.mapNotNull { (id, activity) ->
                    activity.preview?.let { id to it }
                }.toMap()
                for (connection in connections) connection.activity(previews) { activities[it]?.chatId }
                delay(120)
            }
        }
    }

    private val topologyChanged = Channel<Unit>(Channel.CONFLATED)

    /** 状态变化时合并相邻通知。平台连接独立于 agent 生命周期，空闲时也要检查连接状态。 */
    fun observeTopology(scope: CoroutineScope, read: suspend () -> Topology) {
        scope.launch {
            while (isActive) {
                withTimeoutOrNull(5_000) { topologyChanged.receive() }
                if (connections.isEmpty()) continue
                delay(100)
                val graph = read()
                for (connection in connections) connection.topology(graph)
            }
        }
    }

    fun refreshTopology() {
        topologyChanged.trySend(Unit)
    }

    fun connect(session: InspectorSession, queries: InspectorQueries, owner: (String) -> String?) =
        InspectorConnection(session.chatId, owner, queries::records) { connections.remove(it) }.also {
            connections += it
            refreshTopology()
            activityChanged.trySend(Unit)
        }

    private fun broadcast(event: InspectorEvent) {
        for (connection in connections) connection.publish(event)
        when (event.event) {
            null, is AgentEvent.RunEnded, is AgentEvent.TaskStarted, is AgentEvent.TaskCompleted,
            is AgentEvent.RequestFailed, is AgentEvent.RequestCompleted,
            is AgentEvent.CompactionStarted, is AgentEvent.CompactionFailed,
            is AgentEvent.CompactionCompleted, AgentEvent.CompactionCancelled -> refreshTopology()
            else -> Unit
        }
    }

    fun observe(agent: Agent) {
        fun publish(type: String, event: AgentEvent? = null, state: AgentState = agent.state.value) {
            if (connections.isEmpty()) return
            broadcast(InspectorEvent(
                type, agent.chatId, agent.id, agent.instanceId, state, event,
                parentId = agent.parentMailbox?.ownerId,
            ))
        }

        val activity = AgentActivity(agent.chatId)
        activities[agent.instanceId] = activity
        publish("created")
        val unsubscribe = agent.addEventListener {
            if (activity.update(it) && connections.isNotEmpty()) activityChanged.trySend(Unit)
            publish("agent", it)
        }
        val states = agent.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.state.collect { publish("state", state = it) }
        }
        agent.addCloseListener {
            unsubscribe()
            states.cancel()
            activities.remove(agent.instanceId)
            if (activity.preview != null) activityChanged.trySend(Unit)
            publish("removed")
        }
    }

    fun observe(session: ChatSession, scope: CoroutineScope) {
        val unsubscribe = session.addTimelineListener { mutation ->
            broadcast(InspectorEvent("timeline", session.chatId, mutation = mutation))
        }
        scope.coroutineContext.job.invokeOnCompletion { unsubscribe() }
        val scheduler = session.scheduler ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.changes.collect {
                broadcast(InspectorEvent("scheduler", session.chatId, scheduler = it))
            }
        }
    }
}
