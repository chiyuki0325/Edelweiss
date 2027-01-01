package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.InMemoryBackgroundTaskStore
import ink.chyk.edelweiss.agent.background.KILL_TASK_TOOL_NAME
import ink.chyk.edelweiss.agent.compaction.CompactionHook
import ink.chyk.edelweiss.agent.compaction.safeContextWindow
import ink.chyk.edelweiss.agent.events.InMemoryRuntimeEventStore
import ink.chyk.edelweiss.agent.events.RuntimeEventArrived
import ink.chyk.edelweiss.agent.subagent.AgentMessageArrived
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.SubagentStarted
import ink.chyk.edelweiss.agent.events.RuntimeEventPublisher
import ink.chyk.edelweiss.agent.session.InMemorySession
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.EventObservation
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.PersistentBackgroundTaskStore
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.subagent.AgentMailbox
import ink.chyk.edelweiss.agent.subagent.AgentMailboxStore
import ink.chyk.edelweiss.agent.subagent.MESSAGE_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SPAWN_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SubagentManager
import ink.chyk.edelweiss.agent.subagent.SubagentResultHook
import ink.chyk.edelweiss.agent.subagent.messageAgentTool
import ink.chyk.edelweiss.agent.subagent.spawnAgentTool
import ink.chyk.edelweiss.llm.LlmApi
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory

/**
 * Edelweiss-Next 中统一持有所有存活 [Agent] 的注册表。
 *
 * 各种 agent 都通过这里按 id 获取：同一个 id 仍存活时返回原对象，不存在时按调用方
 * 提供的 [AgentSpec] 创建。注册表不保存配方，也不负责自动重建；被移除后由调用方用同一个 id
 * 重新装配，持久化的 Session 按 agent ID 读取历史。
 *
 * 标记为 [AgentSpec.evictable] 的 agent 为临时可淘汰 agent，受 [maxEvictable] 限制
 * 即不会确保在内存中稳定存活
 * 新建可淘汰 agent 超过上限时，按 [Agent.lastActiveAt] 从最久未活跃的空闲 agent 开始淘汰并关闭。
 * 常驻 agent 和运行中的 agent 不会被自动淘汰。
 */
class AgentRegistry(
    private val database: Database,
    llms: Map<String, LlmApi>,
    private val backgroundTaskRepository: BackgroundTaskRepository? = null,
    private val runtimeEventRepository: RuntimeEventRepository? = null,
    private val mailboxStore: AgentMailboxStore? = null,
    pools: Map<String, Int>? = null,
    private val maxEvictable: Int = DEFAULT_MAX_EVICTABLE,
    private val onCreated: ((Agent) -> Unit)? = null,
    private val runRepository: AgentRunRepository? = null,
) : AutoCloseable {
    private val llms: Map<String, LlmApi> = llms.toMap()
    private val poolLimits: Map<String, Int> =
        DEFAULT_POOL_LIMITS + mapOf(DEFAULT_POOL to maxEvictable) + pools.orEmpty()
    init {
        require(maxEvictable >= 0) { "maxEvictable must not be negative" }
        require(poolLimits.values.all { it >= 0 }) { "pool limits must not be negative" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val agents = ConcurrentHashMap<String, Agent>()
    @Volatile private var closed = false

    val all: Collection<Agent> get() = agents.values

    fun find(id: String): Agent? = agents[id]

    internal suspend fun restoreNotifications(agent: Agent) {
        for (source in agent.eventSources) source.restore(agent.id, database)
    }

    /**
     * 获取或按配方创建指定 [id] 的 [Agent]。
     *
     * 配方以 lambda 延迟提供，命中已存活实例时不会执行。
     */
    fun getOrCreate(
        id: String,
        parentMailbox: AgentMailbox? = null,
        spec: () -> AgentSpec,
    ): Agent {
        require(id.isNotBlank()) { "agentId must not be blank" }
        check(!closed) { "AgentRegistry is closed" }
        var created = false
        val agent = agents.computeIfAbsent(id) {
            created = true
            createAgent(id, spec(), parentMailbox)
        }
        if (closed && agents.remove(id, agent)) {
            agent.close()
            error("AgentRegistry is closed")
        }
        if (created) {
            runCatching { onCreated?.invoke(agent) }
                .onFailure { logger.warn("Agent creation listener failed: agentId={}", id, it) }
            if (agent.evictable) evictOverflow(protectedId = id)
        }
        return agent
    }

    /** 移除并关闭指定 [id] 的 [Agent]；不存在时返回 false。 */
    fun remove(id: String): Boolean {
        val removed = agents.remove(id) ?: return false
        removed.close()
        return true
    }

    /** 按 LRU 规则主动清理超出 [maxEvictable] 的空闲可淘汰 agent，返回实际淘汰数。 */
    fun evictIdle(): Int = evictOverflow(protectedId = null)

    /** 关闭所有仍存活的 [Agent]，释放其内部协程作用域。 */
    override fun close() {
        closed = true
        val closing = agents.keys.toList().mapNotNull { agents.remove(it) }
        // 每个 Agent 关闭时最多等 3s 让后台进程树退出。
        // close() 内部是阻塞等待，必须切到 IO 线程池，否则 runBlocking 的单线程事件循环会被第一个 Agent 堵死，
        // 其余 Agent 排不上队，并发退化成串行 N × 3s。
        runBlocking(Dispatchers.IO) {
            supervisorScope {
                closing.forEach { agent -> launch { runCatching { agent.close() } } }
            }
        }
    }

    // 按照 LRU 规则，淘汰空闲的可淘汰 agent，返回实际淘汰数。被保护的 id 不会被淘汰。
    private fun evictOverflow(protectedId: String?): Int {
        var evicted = 0
        val byPool = agents.values.filter { it.evictable }.groupBy { it.pool }
        for ((pool, entries) in byPool) {
            val limit = poolLimits[pool] ?: DEFAULT_MAX_EVICTABLE
            var excess = entries.size - limit
            if (excess <= 0) continue

            val candidates = entries
                .filter { it.id != protectedId && it.state.value == AgentState.IDLE }
                .sortedBy { it.lastActiveAt }
            for (agent in candidates) {
                if (excess <= 0) break
                if (agent.closeIfIdle() && agents.remove(agent.id, agent)) {
                    evicted++
                    excess--
                }
            }
        }
        return evicted
    }

    private fun createAgent(id: String, spec: AgentSpec, parentMailbox: AgentMailbox?): Agent {
        val llm = requireNotNull(llms[spec.model]) { "Unknown model: ${spec.model}" }
        val contextWindowTokens = spec.contextWindowTokens ?: llm.config.contextWindowTokens
        val agent = Agent(id, spec, contextWindowTokens, parentMailbox) { instance ->
            agents.remove(id, instance)
            instance.close()
        }
        val session = if (spec.persistent) SqliteSession(id, database) else InMemorySession(id)
        val runtimeStore = if (spec.persistent && runtimeEventRepository != null) {
            runtimeEventRepository
        } else InMemoryRuntimeEventStore()
        val render = spec.renderWorkMetadata
        fun message(xml: String) = ModelItem.of(inputMessage("user", xml))
        val runtimeSource = EventObservation(
            name = "runtime",
            restorePending = false,
            persistent = runtimeStore is RuntimeEventRepository,
            load = { runtimeStore.loadAfter(id, it) },
            id = { it.id },
            reason = { RuntimeEventArrived(it.id, it.type, it.metadata) },
            project = { Observation(it.at, message(it.renderXml(render))) },
        )
        val runtimeEvents = RuntimeEventPublisher(id, runtimeStore, onArrival = runtimeSource::notifyArrival)
        val persistentTasks = if (spec.backgroundThreshold != null && spec.persistent) {
            backgroundTaskRepository?.let { PersistentBackgroundTaskStore(agentId = id, repository = it) }
        } else null
        val taskStore = spec.backgroundThreshold?.let { persistentTasks ?: InMemoryBackgroundTaskStore(id) }
        val backgroundSource = taskStore?.let { store ->
            EventObservation(
                name = "background",
                restorePending = true,
                persistent = persistentTasks != null,
                load = store::completedAfter,
                id = { it.completionId },
                reason = { BackgroundTaskCompleted(it.id, it.metadata) },
                project = { Observation(it.completedAt, message(it.renderCompletionXml(render))) },
            )
        }
        val backgroundTasks = if (taskStore != null) {
            BackgroundTaskManager(
                owner = agent,
                store = taskStore,
                outputLimiter = spec.outputLimiter,
                runtimeEvents = runtimeEvents,
                heartbeatConfig = spec.backgroundHeartbeat,
                onCompletion = checkNotNull(backgroundSource)::notifyArrival,
            )
        } else null
        val resolvedMailboxStore = mailboxStore ?: parentMailbox?.store
        val mailbox = spec.subagents?.let {
            AgentMailbox(agent, requireNotNull(resolvedMailboxStore) {
                "Agent $id requires AgentRegistry.mailboxStore to spawn subagents"
            })
        }
        val subagentManager = if (spec.subagents != null) {
            SubagentManager(
                mailbox = requireNotNull(mailbox),
                holder = agent,
                registry = this,
                store = requireNotNull(resolvedMailboxStore),
                spec = spec.subagents,
                holderModel = spec.model,
                holderChatId = spec.chatId,
                holderBackgroundThreshold = spec.backgroundThreshold,
                holderOutputLimiter = spec.outputLimiter,
            )
        } else {
            null
        }
        agent.attachSubagentSupport(resolvedMailboxStore.takeIf { parentMailbox != null || mailbox != null }, subagentManager, mailbox?.arrivals ?: emptyFlow())
        val mailSource = agent.inbox?.let { store ->
            EventObservation(
                name = "mailbox",
                restorePending = true,
                persistent = spec.persistent && store is AgentMessageRepository,
                load = { store.load(id, it) },
                id = { it.id },
                reason = {
                    if (it.type == AgentMessageType.TASK) SubagentStarted(id)
                    else AgentMessageArrived(it.id, it.metadata)
                },
                project = { Observation(it.at, message(it.copy(parentId = parentMailbox?.ownerId).render(render))) },
            )
        }
        // 启用后台任务的 Agent 自动附带 kill_task，模型才能终止自己启动的长时任务
        var tools = spec.tools(agent)
        if (subagentManager != null && tools.none { it.name == SPAWN_AGENT_TOOL_NAME }) {
            tools = tools + spawnAgentTool(subagentManager)
        }
        val needsMessageTool = subagentManager != null || parentMailbox != null
        if (needsMessageTool && tools.none { it.name == MESSAGE_AGENT_TOOL_NAME }) {
            tools = tools + messageAgentTool(agent)
        }
        if (backgroundTasks != null && tools.none { it.name == KILL_TASK_TOOL_NAME }) {
            tools = tools + backgroundTasks.killTaskTool
        }
        agent.attachTools(tools)

        val inputLimit = if (spec.compaction == null) {
            contextWindowTokens
        } else {
            safeContextWindow(contextWindowTokens, llm.config.effectiveContextWindowPercent)
        }
        val hooks = buildList {
            addAll(spec.hooks(agent))
            if (parentMailbox != null) add(SubagentResultHook(agent.id, parentMailbox, spec.maxSteps))
            spec.compaction?.let { add(CompactionHook(agent, llm, it, inputLimit)) }
        }
        val loop = AgentLoop(
            session = session,
            systemPrompt = spec.systemPrompt(agent),
            observe = spec.observe,
            itemRenderer = spec.itemRenderer,
            trailingPrompt = spec.trailingPrompt,
            inputLimit = inputLimit,
            hooks = hooks,
            id = id,
            llm = llm,
            chatId = spec.chatId,
            tools = tools,
            tempStates = agent.tempStates,
            maxSteps = spec.maxSteps,
            toolOutputMaxBytes = spec.toolOutputMaxBytes,
            outputLimiter = spec.outputLimiter,
            backgroundTasks = backgroundTasks,
            backgroundThreshold = spec.backgroundThreshold,
            maxConcurrentToolCalls = spec.maxConcurrentToolCalls,
            runRepository = runRepository,
        )

        // getting everything together... Bang!
        agent.assemble(session, loop, tools, backgroundTasks, runtimeEvents)

        agent.mountEvents(runtimeSource, backgroundSource, mailSource)
        return agent
    }

    companion object {
        const val DEFAULT_MAX_EVICTABLE = 64

        /** 默认的可淘汰 agent 池子名。 */
        const val DEFAULT_POOL = "default"

        /** 子代理常驻池的池子名。 */
        const val SUBAGENT_POOL = "subagent"

        /** 没有配置时各池子默认的常驻上限。 */
        val DEFAULT_POOL_LIMITS: Map<String, Int> = mapOf(
            DEFAULT_POOL to DEFAULT_MAX_EVICTABLE,
            SUBAGENT_POOL to DEFAULT_MAX_EVICTABLE,
        )
    }
}
