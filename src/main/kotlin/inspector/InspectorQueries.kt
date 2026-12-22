package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.chat.ChatSession
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class Node(
    val id: String,
    val kind: String,
    val key: String,
    val label: String,
    val state: String? = null,
    val instanceId: String? = null,
    val taskId: Long? = null,
)

@Serializable
internal data class Edge(val from: String, val to: String, val kind: String)

@Serializable
internal data class Topology(val nodes: List<Node>, val edges: List<Edge>)

internal class InspectorQueries(private val app: EdelweissApp) {
    fun topology(): Topology {
        val nodes = mutableListOf<Node>()
        val edges = mutableListOf<Edge>()
        val sessions = app.chatSessionRegistry.all.associateBy { it.chatId }
        val agents = app.agentRegistry.all.filterNot { it.isClosing }.associateBy { it.id }
        for (client in app.platformClients) {
            val state = when {
                client.isConnected -> "CONNECTED"
                client.isRunning -> "DISCONNECTED"
                else -> "STOPPED"
            }
            nodes += Node("client:${client.platform}", "client", client.platform, client.platform, state)
        }
        for ((id, adapter) in app.adapters) {
            nodes += Node("adapter:$id", "adapter", id, adapter.javaClass.simpleName)
            edges += Edge("client:${adapter.client.platform}", "adapter:$id", "client")
        }
        for ((id, chat) in sessions) {
            val state = if (chat.scheduler?.isOffline == true) "OFFLINE" else "ONLINE"
            nodes += Node("chat:$id", "chat", id, chat.title ?: id, state)
            edges += Edge("adapter:$id", "chat:$id", "adapter")
        }
        for ((id, agent) in agents) {
            nodes += Node("agent:$id", "agent", id, agent.kind.name, agent.state.value.name, agent.instanceId)
            val parent = agent.parentMailbox?.ownerId
            val chat = sessions[agent.chatId]
            if (parent != null && parent in agents) {
                edges += Edge("agent:$parent", "agent:$id", "child")
            } else if (chat != null) {
                val relation = if (chat.agent === agent) "primary" else "associated"
                edges += Edge("chat:${chat.chatId}", "agent:$id", relation)
            }
            for ((taskId, tool) in agent.activeTaskNames()) {
                val nodeId = "task:$id:$taskId"
                nodes += Node(nodeId, "task", id, tool, "RUNNING", agent.instanceId, taskId)
                edges += Edge("agent:$id", nodeId, "task")
            }
        }
        return Topology(nodes, edges)
    }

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
        put("title", chat.title)
        put("agentId", chat.agent?.id)
        put("platform", chat.adapter.client.platform)
        put("scheduler", chat.scheduler?.chatSnapshot()?.toJson() ?: JsonNull)
    }

    fun agent(agent: Agent) = buildJsonObject {
        put("id", agent.id)
        put("instanceId", agent.instanceId)
        put("chatId", agent.chatId)
        put("kind", agent.kind.name)
        put("parentId", agent.parentMailbox?.ownerId)
        put("model", agent.model)
        put("modelName", app.config.models[agent.model]?.model)
        put("contextWindowTokens", agent.contextWindowTokens)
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

    suspend fun steps(id: String, before: Long?, limit: Int): JsonObject? {
        val agent = app.agentRegistry.find(id)
        val rows = if (agent != null && !agent.persistJournal) {
            agent.recentSteps().asReversed().asSequence()
                .filter { before == null || it.seq < before }.take(limit + 1).toList()
        } else {
            app.agentSteps.latest(id, before, limit + 1)
        }
        if (agent == null && rows.isEmpty() && before == null) return null
        return buildJsonObject {
            put("steps", json(rows.take(limit)))
            put("nextBefore", if (rows.size > limit) rows[limit - 1].seq else null)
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
}
