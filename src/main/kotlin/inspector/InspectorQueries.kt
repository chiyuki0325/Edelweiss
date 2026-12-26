package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.chat.ChatAgentScheduler
import ink.chyk.edelweiss.chat.ChatSession
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.llm.persistence.ModelUsageBucket
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

@Serializable
internal data class Node(
    val id: String,
    val kind: String,
    val key: String,
    val label: String,
    val state: String? = null,
    val instanceId: String? = null,
    val taskId: Long? = null,
    val debounceWindow: ChatAgentScheduler.DebounceWindow? = null,
    val failure: String? = null,
    val modelName: String? = null,
    val compacting: Boolean? = null,
    val connectedAtMs: Long? = null,
    val sessionCount: Int? = null,
    val lastMessageAtMs: Long? = null,
    val pendingMessages: Int? = null,
    @kotlinx.serialization.Transient val chatId: String? = null,
)

@Serializable
internal data class Edge(
    val from: String,
    val to: String,
    val kind: String,
    val triggers: List<JsonObject> = emptyList(),
)

@Serializable
internal data class Topology(val nodes: List<Node>, val edges: List<Edge>) {
    fun forChat(chatId: String?): Topology {
        if (chatId == null) return this
        val visible = nodes.filter { it.chatId == chatId }
        val ids = visible.mapTo(mutableSetOf()) { it.id }
        return Topology(visible, edges.filter { it.from in ids && it.to in ids })
    }
}

internal class InspectorQueries(private val app: EdelweissApp) {
    //region 聊天标题

    private val titles = ConcurrentHashMap<String, String>()
    private val logger = LoggerFactory.getLogger(javaClass)

    private fun title(chat: ChatSession): String? = chat.title?.takeIf { it.isNotBlank() } ?: titles[chat.chatId]

    suspend fun resolveTitle(chat: ChatSession) {
        while (title(chat) == null) {
            if (!chat.adapter.client.isConnected) {
                delay(2_000)
                continue
            }
            try {
                val name = chat.adapter.getTitle()
                if (name.isNotBlank() && name != chat.chatId) {
                    titles[chat.chatId] = name
                    return
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Could not fetch chat title: chatId={}", chat.chatId, error)
            }
            delay(60_000)
        }
    }

    //endregion

    //region 拓扑和模型用量

    suspend fun topology(): Topology {
        val nodes = mutableListOf<Node>()
        val edges = mutableListOf<Edge>()
        val sessions = app.chatSessionRegistry.all.associateBy { it.chatId }
        val agents = app.agentRegistry.all.filterNot { it.isClosing }.associateBy { it.id }
        val sessionCounts = sessions.values.groupingBy { it.adapter.client }.eachCount()
        for (client in app.platformClients) {
            val connectedAtMs = client.connectedAtMs
            val state = when {
                connectedAtMs != null -> "CONNECTED"
                client.isRunning -> "DISCONNECTED"
                else -> "STOPPED"
            }
            nodes += Node(
                "client:${client.platform}", "client", client.platform, client.platform, state,
                connectedAtMs = connectedAtMs, sessionCount = sessionCounts[client] ?: 0,
            )
        }
        for ((id, adapter) in app.adapters) {
            nodes += Node("adapter:$id", "adapter", id, adapter.javaClass.simpleName, chatId = id)
            edges += Edge("client:${adapter.client.platform}", "adapter:$id", "client")
        }
        for ((id, chat) in sessions) {
            val state = if (chat.scheduler?.isOffline == true) "OFFLINE" else "ONLINE"
            val activity = chat.messageActivity()
            nodes += Node(
                "chat:$id", "chat", id, title(chat) ?: id, state,
                debounceWindow = chat.scheduler?.debounceWindow, chatId = id,
                lastMessageAtMs = activity?.lastMessageAtMs, pendingMessages = activity?.pendingMessages,
            )
            edges += Edge("adapter:$id", "chat:$id", "adapter")
        }
        val failures = app.modelRequests.lastFailures(agents.keys)
        val runFailures = app.agentRuns.lastFailureTypes(agents.keys)
        for ((id, agent) in agents) {
            val failure = failures[id]
            nodes += Node(
                "agent:$id", "agent", id, agent.kind.name, agent.state.value.name, agent.instanceId,
                chatId = agent.chatId,
                modelName = app.config.models[agent.model]?.model ?: agent.model,
                compacting = agent.isCompacting,
                failure = runFailures[id] ?: failure?.let { row ->
                    row.error?.let { it.status?.let { code -> "HTTP $code" } ?: it.type.substringAfterLast('.') }
                        ?: row.status
                },
            )
            val parent = agent.parentMailbox?.ownerId
            val chat = sessions[agent.chatId]
            if (parent != null && parent in agents) {
                edges += Edge("agent:$parent", "agent:$id", "child")
            } else if (chat != null) {
                val primary = chat.agent === agent
                val triggers = if (primary) chat.scheduler?.runTriggers.orEmpty() else emptyList()
                edges += Edge(
                    "chat:${chat.chatId}", "agent:$id", if (primary) "primary" else "associated",
                    triggers.map { it.toTriggerJson() },
                )
            }
            for ((taskId, tool) in agent.activeTaskNames()) {
                val nodeId = "task:$id:$taskId"
                nodes += Node(nodeId, "task", id, tool, "RUNNING", agent.instanceId, taskId, chatId = agent.chatId)
                edges += Edge("agent:$id", nodeId, "task")
            }
        }
        return Topology(nodes, edges)
    }

    data class Usage(val start: Long, val end: Long, val buckets: List<ModelUsageBucket>)

    suspend fun usage(hours: Int): Usage {
        val end = (Clock.System.now().epochSeconds / 3600 + 1) * 3600
        val start = end - hours * 3600L
        val usage = app.modelRequests.usage(fromHourNs = start * 1_000_000_000, untilHourNs = end * 1_000_000_000)
        return Usage(start, end, usage)
    }

    fun models(usage: Usage, previous: Usage? = null): JsonObject {
        val known = previous?.takeIf { it.start == usage.start }?.buckets?.toHashSet()
        return buildJsonObject {
            if (known == null) {
                put("start", usage.start)
                put("end", usage.end)
                put("models", modelInfo)
            }
            putJsonArray(if (known == null) "buckets" else "changedBuckets") {
                for (bucket in usage.buckets) {
                    if (known != null && bucket in known) continue
                    addJsonObject {
                        put("chatId", bucket.chatId)
                        put("modelKey", bucket.modelKey)
                        put("hour", bucket.hourStartNs / 1_000_000_000)
                        put("calls", bucket.calls)
                        put("failures", bucket.failures)
                        put("retries", bucket.retries)
                        put("inputTokens", bucket.inputTokens)
                        put("outputTokens", bucket.outputTokens)
                        put("cacheReadTokens", bucket.cacheReadTokens)
                        put("cacheMeasuredInputTokens", bucket.cacheMeasuredInputTokens)
                        put("cacheMeasuredCalls", bucket.cacheMeasuredCalls)
                    }
                }
            }
        }
    }

    private val modelInfo = buildJsonObject {
        for ((key, config) in app.config.models) {
            putJsonObject(key) {
                put("name", config.model)
                put("format", config.apiFormat.name)
                put("contextWindowTokens", config.contextWindowTokens)
            }
        }
    }

    //endregion

    //region 节点详情

    fun client(id: String): JsonObject? {
        val client = app.platformClients.find { it.platform == id } ?: return null
        return buildJsonObject {
            put("platform", client.platform)
            put("running", client.isRunning)
            put("connected", client.isConnected)
            put("chatIds", json(app.adapters.filterValues { it.client === client }.keys))
        }
    }

    fun adapter(id: String): JsonObject? {
        val adapter = app.adapters[id] ?: return null
        return buildJsonObject {
            put("chatId", id)
            put("platform", adapter.client.platform)
            put("adapter", adapter.javaClass.simpleName)
            putJsonArray("capabilities") {
                if (adapter is HistoryAdapter) add("history")
                if (adapter is ReactionAdapter) add("reaction")
                if (adapter is TypingAdapter) add("typing")
                if (adapter is TypingPollAdapter) add("typingPoll")
                if (adapter is InstantViewAdapter) add("instantView")
                if (adapter is PlatformApiAdapter) add("platformApi")
            }
        }
    }

    fun chat(chat: ChatSession) = buildJsonObject {
        put("chatId", chat.chatId)
        put("title", title(chat))
        put("agentId", chat.agent?.id)
        put("platform", chat.adapter.client.platform)
        put("scheduler", chat.scheduler?.chatSnapshot()?.toJson() ?: JsonNull)
    }

    suspend fun agent(agent: Agent) = buildJsonObject {
        val run = app.agentRuns.latest(agent.id, limit = 1).firstOrNull()
        put("lastRun", json(run))
        put("failure", json(app.modelRequests.lastFailures(listOf(agent.id))[agent.id]))
        put("id", agent.id)
        put("instanceId", agent.instanceId)
        put("chatId", agent.chatId)
        put("kind", agent.kind.name)
        put("parentId", agent.parentMailbox?.ownerId)
        put("model", agent.model)
        put("modelName", app.config.models[agent.model]?.model)
        put("contextWindowTokens", agent.contextWindowTokens)
        put("maxContextTokens", agent.maxContextTokens)
        put("cacheUsage", json(agent.cacheUsage))
        put("persistJournal", agent.persistJournal)
        put("evictable", agent.evictable)
        put("pool", agent.pool)
        put("state", agent.state.value.name)
        put("lastActiveAt", agent.lastActiveAt.toString())
        put("closing", agent.isClosing)
        put("compacting", agent.isCompacting)
        put("readUpToSeq", agent.readUpToSeq)
        put("handledUpToSeq", agent.handledUpToSeq)
        put("lastCompletedStepId", agent.lastCompletedStepId)
        put("hasUnfinishedToolLoop", agent.hasUnfinishedToolLoop)
        val request = agent.lastRequest
        put("lastRequestSeq", request?.snapshot?.seq)
        put("attempt", request?.attempt)
        put("activeTasks", json(agent.activeBackgroundTasks))
        put("tools", json(agent.tools.map { it.toLlmTool() }))
    }

    suspend fun records(update: InspectorEvent): JsonObject? {
        val id = update.agentId ?: return null
        val event = update.event
        if (event is AgentEvent.RequestDelta) return null
        return buildJsonObject {
            when (event) {
                is AgentEvent.RunStarted -> {
                    val run = app.agentRuns.latest(id, limit = 1, runId = event.runId).firstOrNull() ?: return null
                    put("run", json(run))
                }
                is AgentEvent.RunEnded -> {
                    val run = app.agentRuns.latest(id, limit = 1, runId = event.runId).firstOrNull() ?: return null
                    put("run", json(run))
                    if (event.reason == RunEndReason.INTERRUPTED) {
                        val step = app.agentSteps.latest(id, before = null, limit = 1).firstOrNull()
                        if (step?.status == StepStatus.ABORTED && step.stepStartedAt >= run.startedAt)
                            put("abortedStep", json(step))
                    }
                    if (event.reason != RunEndReason.COMPLETED)
                        put("requests", json(app.modelRequests.forRuns(listOf(event.runId))))
                    put("errors", json(app.agentRuns.errors(id, runIds = listOf(event.runId))))
                }
                is AgentEvent.RequestCompleted -> requestRecord(id, event.seq, event.attempt)
                is AgentEvent.RequestFailed -> requestRecord(id, event.seq, event.attempt)
                is AgentEvent.RequestRetried -> requestRecord(id, event.seq, event.attempt)
                is AgentEvent.CompactionCompleted, is AgentEvent.CompactionFailed -> {
                    val request = app.modelRequests.latest(
                        agentId = id, purpose = RequestPurpose.COMPACTION, until = update.at, limit = 1,
                    )
                    put("requests", json(request))
                    if (event is AgentEvent.CompactionFailed)
                        put("errors", json(app.agentRuns.errors(id, until = update.at, limit = 1)))
                }
                is AgentEvent.ToolCallEnded -> {
                    if (event.cancelled || (event.error == null && event.outcome?.isError != true)) return null
                    put("errors", json(app.agentRuns.errors(id, callId = event.callId, limit = 1)))
                }
                else -> return null
            }
            if (event is AgentEvent.RequestFailed || event is AgentEvent.RequestRetried ||
                event is AgentEvent.CompactionFailed || event is AgentEvent.RunEnded
            ) put("failure", json(app.modelRequests.lastFailures(listOf(id))[id]))
        }
    }

    private suspend fun JsonObjectBuilder.requestRecord(id: String, seq: Long, attempt: Int) {
        put("requests", json(app.modelRequests.latest(agentId = id, seq = seq, attempt = attempt, limit = 1)))
    }

    suspend fun steps(id: String, before: Long?, limit: Int): JsonObject? {
        val agent = app.agentRegistry.find(id)
        val rows = if (agent != null && !agent.persistJournal) {
            agent.recentSteps().asReversed().asSequence()
                .filter { before == null || it.seq <= before }.take(limit + 2).toList()
        } else {
            app.agentSteps.latest(id, before?.takeIf { it < Long.MAX_VALUE }?.plus(1), limit + 2)
        }
        val boundary = rows.firstOrNull { it.seq == before }
        val page = if (boundary != null) rows.drop(1) else rows
        val next = page.getOrNull(limit - 1)?.takeIf { page.size > limit }
        val issues = app.modelRequests.latest(
            agentId = id, from = next?.stepStartedAt, until = boundary?.stepStartedAt, issuesOnly = true, limit = limit,
        )
        val errors = app.agentRuns.errors(id, from = next?.stepStartedAt, until = boundary?.stepStartedAt, limit = limit)
        val runs = app.agentRuns.latest(
            id, from = next?.stepStartedAt, until = boundary?.stepStartedAt, limit = limit, abnormalOnly = true,
        )
        if (agent == null && page.isEmpty() && issues.isEmpty() && errors.isEmpty() && runs.isEmpty() && before == null) return null
        return buildJsonObject {
            put("steps", json(page.take(limit)))
            put("issues", json(issues))
            put("errors", json(errors))
            put("runs", json(runs))
            put("nextBefore", next?.seq)
        }
    }

    suspend fun runs(id: String, before: Long?, limit: Int): JsonObject {
        val rows = app.agentRuns.latest(id, before = before, limit = limit + 1)
        val page = rows.take(limit)
        val ids = page.map { it.runId }
        val requests = app.modelRequests.forRuns(ids).groupBy { it.runId }
        val errors = app.agentRuns.errors(id, runIds = ids).groupBy { it.runId }
        return buildJsonObject {
            putJsonArray("runs") {
                for (run in page) addJsonObject {
                    json(run).jsonObject.forEach { (key, value) -> put(key, value) }
                    put("requests", json(requests[run.runId].orEmpty()))
                    put("errors", json(errors[run.runId].orEmpty()))
                }
            }
            put("nextBefore", if (rows.size > limit) page.last().id else null)
        }
    }

    suspend fun requests(agentId: String?, chatId: String?, before: Long?, hours: Int, issuesOnly: Boolean): JsonObject {
        val from = Instant.fromEpochSeconds((Clock.System.now().epochSeconds / 3600 + 1 - hours) * 3600L)
        val rows = app.modelRequests.latest(
            agentId = agentId, chatId = chatId, before = before, from = from, limit = 26, issuesOnly = issuesOnly,
        )
        return buildJsonObject {
            put("requests", json(rows.take(25)))
            put("nextBefore", if (rows.size > 25) rows[24].id else null)
        }
    }

    suspend fun tasks(agent: Agent) = buildJsonObject {
        put("active", json(agent.activeBackgroundTasks))
        put("completed", json(app.backgroundTaskRepository.loadCompletedAfter(agent.id)))
    }

    suspend fun mailbox(agent: Agent) = buildJsonObject {
        put("children", json(app.agentMessages.childIds(agent.id)))
        put("messages", json(app.agentMessages.load(agent.id, after = 0)))
    }

    //endregion
}
