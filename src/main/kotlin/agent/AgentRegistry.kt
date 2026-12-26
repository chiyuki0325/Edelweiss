package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.InMemoryBackgroundTaskStore
import ink.chyk.edelweiss.agent.background.KILL_TASK_TOOL_NAME
import ink.chyk.edelweiss.agent.compaction.ContextBudgetHook
import ink.chyk.edelweiss.agent.compaction.ContextCompactor
import ink.chyk.edelweiss.agent.compaction.ContextOverflow
import ink.chyk.edelweiss.agent.events.InMemoryRuntimeEventStore
import ink.chyk.edelweiss.agent.events.RuntimeEventTimeline
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.PersistentBackgroundTaskStore
import ink.chyk.edelweiss.agent.persistence.PersistentStepJournal
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.agent.subagent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.subagent.AgentMailbox
import ink.chyk.edelweiss.agent.subagent.AgentMailboxStore
import ink.chyk.edelweiss.agent.subagent.MESSAGE_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SPAWN_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SubagentManager
import ink.chyk.edelweiss.agent.subagent.SubagentResultHook
import ink.chyk.edelweiss.agent.subagent.messageAgentTool
import ink.chyk.edelweiss.agent.subagent.spawnAgentTool
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.StepJournal
import ink.chyk.edelweiss.agent.timeline.TemporaryStepJournal
import ink.chyk.edelweiss.agent.tool.LocalToolChoiceHook
import ink.chyk.edelweiss.agent.tool.LocalToolChoicePolicy
import ink.chyk.edelweiss.agent.tool.toLlmTool
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmApi
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.slf4j.LoggerFactory

/**
 * Edelweiss-Next 中统一持有所有存活 [Agent] 的注册表。
 *
 * 各种 agent 都通过这里按 id 获取：同一个 id 仍存活时返回原对象，不存在时按调用方
 * 提供的 [AgentSpec] 创建。注册表不保存配方，也不负责自动重建；被移除后由调用方用同一个 id
 * 重新拼配方创建，journal 在首次 snapshot 时会自动从数据库恢复历史 step。
 *
 * 标记为 [AgentSpec.evictable] 的 agent 为临时可淘汰 agent，受 [maxEvictable] 限制
 * 即不会确保在内存中稳定存活
 * 新建可淘汰 agent 超过上限时，按 [Agent.lastActiveAt] 从最久未活跃的空闲 agent 开始淘汰并关闭。
 * 常驻 agent 和运行中的 agent 不会被自动淘汰。
 */
class AgentRegistry(
    llms: Map<String, LlmApi>,
    private val stepRepository: AgentStepRepository,
    private val progressRepository: AgentProgressRepository,
    private val compactionRepository: AgentCompactionRepository? = null,
    private val backgroundTaskRepository: BackgroundTaskRepository? = null,
    private val runtimeEventRepository: RuntimeEventRepository? = null,
    private val mailboxStore: AgentMailboxStore? = null,
    private val sequencer: SequenceRepository,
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

    /**
     * 处理临时 agent 的自行拆除：摘出注册表并关闭它，同一个 id 的下次调用按调用方配方重新装配。
     *
     * 先摘出再关闭：关闭后它的状态流不再有新的写入，外层订阅者看到的是最后一次状态。
     */
    private fun tearDown(agent: Agent, reason: ContextOverflow) {
        if (!agents.remove(agent.id, agent)) return
        logger.warn(
            "Agent stopped on context overflow: agentId={} estimatedTokens={} contextWindowTokens={}",
            agent.id, reason.estimatedTokens, reason.contextWindowTokens,
        )
        agent.close()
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
        val agent = Agent(id, spec, contextWindowTokens, parentMailbox)
        // 纯内存 agent 的序号只在它自己的上下文里有意义，不必每次取号都写数据库。
        val agentSequencer = if (spec.persistJournal) {
            sequencer
        } else {
            spec.memorySequencer ?: InMemorySequencer()
        }

        val journal: StepJournal = if (spec.persistJournal) {
            PersistentStepJournal(agentId = id, repository = stepRepository)
        } else {
            TemporaryStepJournal(agentId = id)
        }
        val runtimeEvents = RuntimeEventTimeline(
            agentId = id,
            store = if (spec.persistJournal && runtimeEventRepository != null) {
                runtimeEventRepository
            } else {
                InMemoryRuntimeEventStore(agentSequencer)
            },
        )
        val persistentTasks = if (spec.backgroundThreshold != null && spec.persistJournal) {
            backgroundTaskRepository?.let { PersistentBackgroundTaskStore(agentId = id, repository = it) }
        } else null
        val backgroundTasks = if (spec.backgroundThreshold != null) {
            BackgroundTaskManager(
                owner = agent,
                store = persistentTasks ?: InMemoryBackgroundTaskStore(agentId = id, sequencer = agentSequencer),
                outputLimiter = spec.outputLimiter,
                runtimeEvents = runtimeEvents,
                heartbeatConfig = spec.backgroundHeartbeat,
            )
        } else null
        val resolvedMailboxStore = mailboxStore ?: parentMailbox?.store
        val inbox = if (parentMailbox != null || spec.subagents != null) {
            AgentInboxTimeline(id, parentMailbox?.ownerId, requireNotNull(resolvedMailboxStore) {
                "Agent $id requires AgentRegistry.mailboxStore"
            })
        } else {
            null
        }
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
        agent.attachSubagentSupport(inbox, subagentManager, mailbox?.arrivals ?: emptyFlow())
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

        val externalTimelines = buildList {
            addAll(spec.externalTimelines)
            if (inbox != null) add(inbox)
            if (backgroundTasks != null) add(backgroundTasks.timeline)
            add(runtimeEvents)
        }

        val context = AgentContext(
            agentId = id,
            externalTimelines = externalTimelines,
            journal = journal,
            sequencer = agentSequencer,
            progress = if (spec.persistJournal) progressRepository else null,
            systemPrompt = spec.systemPrompt(agent),
            renderWorkMetadata = spec.renderWorkMetadata,
            leadingEntries = { spec.leadingEntries(agent) },
            restoreSources = { cutoff ->
                spec.restoreSources(cutoff)
                inbox?.restore(cutoff)
                if (backgroundTasks != null && persistentTasks != null) {
                    backgroundTasks.timeline.restore(persistentTasks.loadCompleted(cutoff))
                }
                if (spec.persistJournal && runtimeEventRepository != null) {
                    runtimeEvents.restore(cutoff)
                }
            },
            persistState = spec.persistState,
            trailingPrompt = { spec.trailingPrompt(agent) },
            trailingData = { spec.trailingData(agent) },
            compactionRepository = if (spec.persistJournal) compactionRepository else null,
            trimStaleSteps = spec.trimStaleSteps,
            currentModelName = llm.config.model,
        )
        val llmTools = tools.map { it.toLlmTool() }
        val compactor = spec.compaction?.let { compactionSpec ->
            requireNotNull(compactionRepository) {
                "Compaction requires AgentRegistry.compactionRepository"
            }
            ContextCompactor(
                context = context,
                compactionLlm = llm,
                chatId = spec.chatId,
                tools = llmTools,
                spec = compactionSpec,
                instructionPrompt = { compactionSpec.instructionPrompt(agent) },
                onEvent = agent::emitEvent,
                runRepository = runRepository,
                contextWindowTokens = contextWindowTokens,
            )
        }
        val budgetHook = ContextBudgetHook(
            compactor = compactor,
            contextWindowTokens = contextWindowTokens,
            toolsTokens = TokenEstimator.estimateTools(llmTools),
            backgroundScope = agent.backgroundScope,
            onOverflow = { reason -> tearDown(agent, reason) },
        )
        val hooks = buildList {
            addAll(spec.hooks(agent))
            if (parentMailbox != null) add(SubagentResultHook(agent.id, parentMailbox, spec.maxSteps))
        }
        val loop = AgentLoop(
            id = id,
            context = context,
            llm = llm,
            chatId = spec.chatId,
            tools = tools,
            tempStates = agent.tempStates,
            hooks = hooks + budgetHook + localToolChoiceHook(id, llm.config, spec.localToolChoice),
            maxSteps = spec.maxSteps,
            toolOutputMaxBytes = spec.toolOutputMaxBytes,
            outputLimiter = spec.outputLimiter,
            backgroundTasks = backgroundTasks,
            backgroundThreshold = spec.backgroundThreshold,
            maxConcurrentToolCalls = spec.maxConcurrentToolCalls,
            runRepository = runRepository,
        )

        // getting everything together... Bang!
        agent.assemble(context, loop, tools, backgroundTasks, compactor, runtimeEvents)
        return agent
    }

    /** 按配方与模型配置解析出真正生效的本地策略；协议层自己能处理的 FORCE / NONE 不需要 hook。 */
    private fun localToolChoiceHook(
        agentId: String,
        model: ModelConfig,
        policy: LocalToolChoicePolicy,
    ): List<AgentHook> {
        val toolChoice = when (policy) {
            LocalToolChoicePolicy.Inherit -> model.toolChoice
            LocalToolChoicePolicy.Disabled -> null
            is LocalToolChoicePolicy.Override -> policy.toolChoice
        }
        return if (toolChoice == ToolChoice.LOCAL_FORCE || toolChoice == ToolChoice.LOCAL_NONE) {
            listOf(LocalToolChoiceHook(agentId, toolChoice, model.localForceMaxRetries))
        } else {
            emptyList()
        }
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
