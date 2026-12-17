package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.database.repos.BackgroundTaskRepository
import ink.chyk.edelweiss.llm.LlmApi
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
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
    private val compactionRepository: AgentCompactionRepository? = null,
    private val backgroundTaskRepository: BackgroundTaskRepository? = null,
    private val sequencer: Sequencer,
    private val maxEvictable: Int = DEFAULT_MAX_EVICTABLE,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
) : AutoCloseable {
    private val llms: Map<String, LlmApi> = llms.toMap()
    init {
        require(maxEvictable >= 0) { "maxEvictable must not be negative" }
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
    fun getOrCreate(id: String, spec: () -> AgentSpec): Agent {
        require(id.isNotBlank()) { "agentId must not be blank" }
        check(!closed) { "AgentRegistry is closed" }
        var created = false
        val agent = agents.computeIfAbsent(id) {
            created = true
            createAgent(id, spec())
        }
        if (closed && agents.remove(id, agent)) {
            agent.close()
            error("AgentRegistry is closed")
        }
        if (created && agent.evictable) {
            evictOverflow(protectedId = id)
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
        val evictableEntries = agents.entries.filter { it.value.evictable }
        var excess = evictableEntries.size - maxEvictable
        if (excess <= 0) return 0

        val candidates = evictableEntries
            .filter { (id, agent) -> id != protectedId && agent.state.value == AgentState.IDLE }
            .sortedBy { it.value.lastActiveAt }

        var evicted = 0
        for ((id, agent) in candidates) {
            if (excess <= 0) break
            if (agent.closeIfIdle() && agents.remove(id, agent)) {
                evicted++
                excess--
            }
        }
        return evicted
    }

    private fun createAgent(id: String, spec: AgentSpec): Agent {
        // 组装几大件：llm api, journal, context, loop
        val agent = Agent(id, spec.evictable)
        val llm = requireNotNull(llms[spec.model]) { "Unknown model: ${spec.model}" }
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
        val backgroundTasks = if (spec.backgroundThreshold != null) {
            val taskStore: BackgroundTaskStore = if (spec.persistJournal && backgroundTaskRepository != null) {
                PersistentBackgroundTaskStore(agentId = id, repository = backgroundTaskRepository)
            } else {
                InMemoryBackgroundTaskStore(agentId = id, sequencer = agentSequencer)
            }
            BackgroundTaskManager(
                store = taskStore,
                outputLimiter = outputLimiter,
            )
        } else {
            null
        }
        // 启用后台任务的 Agent 自动附带 kill_task，模型才能终止自己启动的长时任务
        val specTools = spec.tools(agent)
        val tools = if (backgroundTasks != null && specTools.none { it.name == KILL_TASK_TOOL_NAME }) {
            specTools + backgroundTasks.killTaskTool
        } else {
            specTools
        }

        // 后台任务完成记录在外部世界里就是一条普通时间线，只比别处多一点压缩时推进游标的动作。
        val externalTimelines = if (backgroundTasks != null) {
            spec.externalTimelines + backgroundTasks.timeline
        } else {
            spec.externalTimelines
        }

        val context = AgentContext(
            agentId = id,
            externalTimelines = externalTimelines,
            journal = journal,
            sequencer = agentSequencer,
            systemPromptProvider = { spec.systemPrompt(agent) },
            trailingPrompt = { spec.trailingPrompt(agent) },
            compactionRepository = if (spec.persistJournal) compactionRepository else null,
            trimStaleSteps = spec.trimStaleSteps,
            currentModelName = llm.config.model,
        )
        val compactor = spec.compaction?.let { compactionSpec ->
            val repository = requireNotNull(compactionRepository) {
                "Compaction requires AgentRegistry.compactionRepository"
            }
            ContextCompactor(
                context = context,
                compactionLlm = llm,
                tools = tools.map { it.toLlmTool() },
                spec = compactionSpec,
                instructionPrompt = { compactionSpec.instructionPrompt(agent) },
                repository = repository,
            )
        }
        val budgetHook = ContextBudgetHook(
            compactor = compactor,
            contextWindowTokens = spec.contextWindowTokens ?: llm.config.contextWindowTokens,
            backgroundScope = agent.backgroundScope,
            onOverflow = { reason -> tearDown(agent, reason) },
        )
        val loop = AgentLoop(
            id = id,
            context = context,
            llm = llm,
            tools = tools,
            tempStates = agent.tempStates,
            hooks = spec.hooks(agent) + budgetHook + localToolChoiceHook(id, llm.config, spec.localToolChoice),
            maxSteps = spec.maxSteps,
            toolOutputMaxBytes = spec.toolOutputMaxBytes,
            outputLimiter = outputLimiter,
            backgroundTasks = backgroundTasks,
            backgroundThreshold = spec.backgroundThreshold,
            maxConcurrentToolCalls = spec.maxConcurrentToolCalls,
        )

        // getting everything together... Bang!
        agent.assemble(context, loop, tools, backgroundTasks, compactor)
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
    }
}
