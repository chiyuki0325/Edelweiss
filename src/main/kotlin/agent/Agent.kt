package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.ActiveBackgroundTask
import ink.chyk.edelweiss.agent.background.BackgroundTaskHeartbeatConfig
import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.compaction.CompactionOutcome
import ink.chyk.edelweiss.agent.compaction.ContextCompactor
import ink.chyk.edelweiss.agent.compaction.safeContextWindow
import ink.chyk.edelweiss.agent.events.RuntimeEvent
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.events.RuntimeEventTimeline
import ink.chyk.edelweiss.agent.persistence.PersistentStepJournal
import ink.chyk.edelweiss.agent.subagent.AgentInboxTimeline
import ink.chyk.edelweiss.agent.subagent.AgentMailbox
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.SubagentManager
import ink.chyk.edelweiss.agent.subagent.SubagentSpec
import ink.chyk.edelweiss.agent.timeline.InMemorySequencer
import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.agent.timeline.TemporaryStepJournal
import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.LocalToolChoiceHook
import ink.chyk.edelweiss.agent.tool.LocalToolChoicePolicy
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory

/**
 * 创建 [Agent] 时交给 [AgentRegistry.getOrCreate] 的配方。
 *
 * 配方只在不存在存活实例时用于装配 [AgentContext] 和 [AgentLoop]，注册表不保存它。
 * 配方里交给 agent 的每个回调都收 [Agent]，由 [AgentRegistry] 在建壳之后调用。
 */
data class AgentSpec(
    /** 配置里的模型名，由 [AgentRegistry] 解析为具体的 [ink.chyk.edelweiss.llm.LlmApi]。 */
    val model: String,

    /** 发起这个 agent 的 chat；它的模型用量都记在这个 chat 名下。 */
    val chatId: String,

    /** 装配时渲染一次的系统提示词；整个 agent 生命周期内保持不变。 */
    val systemPrompt: (Agent) -> String = { AgentContext.DEFAULT_SYSTEM_PROMPT },
    /** 返回允许写进模型上下文的 XML 片段，默认不展示工作元数据。 */
    val renderWorkMetadata: WorkMetadataRenderer = { "" },
    /** 锁内捕获、挂在窗口最前端的前置条目（如会话 `<meta>`），位于压缩摘要和正文时间线之前。 */
    val leadingEntries: (Agent) -> List<TimelineEntry> = { emptyList() },
    /** 冷启动时恢复业务时间线切点之后的原文。 */
    val restoreSources: suspend (Long) -> Unit = {},
    /** 在写入摘要的同一个数据库事务里更新切点对应的业务状态。 */
    val persistState: (Long) -> Unit = {},

    /**
     * 每次 step 取快照时动态拼在上下文末尾的尾部提示词（不落盘、不进入 journal）。
     *
     * 返回 null 或空白时不追加；非空时以独立 `LlmMessage.Developer` 附在末尾，保持前方消息前缀缓存稳定。
     */
    val trailingPrompt: suspend (Agent) -> String? = { null },
    /** 尾部指令附带的外部数据，单独以 user 身份发送。 */
    val trailingData: (Agent) -> String? = { null },

    /** 外部世界提供的时间线来源；每条时间线需自行按 seq 升序排列。 */
    val externalTimelines: List<Timeline> = emptyList(),

    val compaction: AgentCompactionSpec? = null,

    /**
     * 模型的物理上下文窗口（token 数）；为 null 时由 [AgentRegistry] 取模型配置里的值。
     *
     * 没配 [compaction] 的 agent 超过窗口即视为用满并由 [AgentRegistry] 摘除；
     * 配了压缩的 agent 用它的 80%（[safeContextWindow]）作为发请求前同步压缩的红线，
     * 以及待压缩前缀超窗时掐头保留的预算上限。
     */
    val contextWindowTokens: Long? = null,

    val tools: (Agent) -> List<AgentTool> = { emptyList() },
    val maxSteps: Int = 64,

    /**
     * 本地工具选择的拦截策略。
     *
     * `LOCAL_FORCE` / `LOCAL_NONE` 写不进协议层，由 [AgentRegistry] 按这里的策略决定是否挂载
     * [LocalToolChoiceHook]：默认跟随模型配置，特定 agent 可以关掉或改成相反的策略。
     */
    val localToolChoice: LocalToolChoicePolicy = LocalToolChoicePolicy.Inherit,

    /** 挂在运行生命周期上的扩展点；[AgentRegistry] 会把上下文预算和本地工具选择的 hook 接在后面。 */
    val hooks: (Agent) -> List<AgentHook> = { emptyList() },

    /** 单次工具调用返回文本的字节上限，超限时由框架做 50%/50% 头尾截断并保存完整结果。 */
    val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,

    /** 工具输出超限时用于把完整结果落盘到工作区 scratchpad 的限制器；默认不落盘。 */
    val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),

    /** 同一时间最多执行多少个工具调用，前台与后台任务都算，超出的调用排队等待。 */
    val maxConcurrentToolCalls: Int = DEFAULT_MAX_CONCURRENT_TOOL_CALLS,

    /**
     * 允许转后台的工具在前台最多同步等待多久；
     * 为 null 时：该 agent 不启用后台任务能力（如临时识图、上下文压缩等一次性 agent）。
     * 非 null 时：启用后台任务能力。[AgentRegistry] 会为该 Agent 创建私有的 [BackgroundTaskManager] **并自动附带 `kill_task` 工具**。
     */
    val backgroundThreshold: Duration? = null,

    /**
     * 后台任务运行中检查的心跳配置；null 时不主动发送 `task_still_running` 心跳（仅在终态推送完成事件）。
     */
    val backgroundHeartbeat: BackgroundTaskHeartbeatConfig? = null,

    /**
     * 为 true 时，一段时间内不使用的话会被回收（如果采用的 AgentContext 是持久化的话可以重建）；
     * 常驻聊天 agent 保持 false。
     * */
    val evictable: Boolean = false,

    /** 为 true 时使用持久化 [PersistentStepJournal]；为 false 时使用纯内存 [TemporaryStepJournal]，不落盘。 */
    val persistJournal: Boolean = true,

    /**
     * 纯内存 agent 使用的时间线序号源。
     *
     * 必须与它交给 [externalTimelines] 的条目共用同一个来源；不填时注册表会为这个 agent
     * 新建一个 [InMemorySequencer]。持久化 agent 始终使用注册表的数据库序号源，不能设置这个字段。
     */
    val memorySequencer: Sequencer? = null,

    /**
     * 为 true 时，进上下文的历史 step 先经过 [StepHistoryTrimmer]：丢掉放旧的、模型没有调用工具的 step，
     * 并把放旧了的超长工具结果收短。原始记录始终留在 journal 里。
     */
    val trimStaleSteps: Boolean = false,

    /**
     * 子代理能力；null 时这个 agent 不能开子代理。
     * 非 null 时内核为它创建私有的 AgentMailbox 和 SubagentManager，自动附带 `spawn_agent` 与 `message_agent`。
     */
    val subagents: SubagentSpec? = null,

    /** 所属池子；evictable = true 时受该池子的上限约束。 */
    val pool: String = AgentRegistry.DEFAULT_POOL,
    val kind: AgentKind = AgentKind.GENERIC,
) {
    init {
        require(model.isNotBlank()) { "model must not be blank" }
        require(chatId.isNotBlank()) { "chatId must not be blank" }
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
        require(maxConcurrentToolCalls > 0) { "maxConcurrentToolCalls must be positive" }
        require(backgroundThreshold == null || backgroundThreshold.isPositive()) {
            "backgroundThreshold must be positive"
        }
        require(backgroundHeartbeat == null || backgroundThreshold != null) {
            "backgroundHeartbeat requires backgroundThreshold"
        }
        require(compaction == null || persistJournal) {
            "In-memory agents (persistJournal = false) do not support compaction"
        }
        require(memorySequencer == null || !persistJournal) {
            "memorySequencer only applies to in-memory agents"
        }
        require(contextWindowTokens == null || contextWindowTokens > 0) {
            "contextWindowTokens must be positive"
        }
        require(subagents == null || persistJournal) {
            "Only persistent agents can spawn subagents"
        }
        require(pool.isNotBlank()) { "pool must not be blank" }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_TOOL_CALLS = 8
    }
}

enum class AgentKind { GENERIC, CHAT, SUBAGENT, VISION }

/**
 * 一个 agent 的运行期实体，持有执行循环与上下文，对外提供启动、打断和状态查询。
 *
 * 实例分两步建出来：[AgentRegistry] 先建壳，
 * 把壳交给配方里的工具工厂和 hook 工厂，再建 [AgentContext] 和 [AgentLoop]，最后用 [assemble] 补上。
 * 配方里的回调因此在建工具、建 hook 的那一刻就能拿到这个 agent。
 *
 * 装配完成之前实例不会进注册表，外面拿不到；调度器、适配器和工具都只持有装配完成后的实例。
 */
class Agent internal constructor(
    val id: String,
    spec: AgentSpec,
    val contextWindowTokens: Long,
    /** 父代理的信箱；顶层 agent 为 null。 */
    val parentMailbox: AgentMailbox? = null,
) : AutoCloseable {
    init {
        require(id.isNotBlank()) { "agentId must not be blank" }
    }

    /** 同一个 [id] 被淘汰后重建时，新旧实例各有自己的标识。 */
    val instanceId = UUID.randomUUID().toString()
    val chatId = spec.chatId
    val kind = spec.kind
    val model = spec.model
    val persistJournal = spec.persistJournal
    val evictable = spec.evictable
    val pool = spec.pool

    /** 本 agent 一次运行期间的临时状态，[AgentLoop] 每次启动时清空。 */
    val tempStates = TemporaryStates()

    /**
     * 不属于任何一次运行的后台工作在这里跑，如上下文压缩；随 agent 关闭一起取消。
     * 这些任务不会随 run 结束被取消，所以和后台任务一样要在 [close] 里显式收掉。
     */
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 子代理能力；没配时为 null。 */
    var subagents: SubagentManager? = null
        private set

    /** 自己的收件箱时间线；既没有父代理也没有子代理时为 null。 */
    var inbox: AgentInboxTimeline? = null
        private set

    /** 子代理发来的新消息，replay = 0；没有子代理时为空。 */
    var arrivals: Flow<AgentMessage> = emptyFlow()
        private set

    private lateinit var context: AgentContext
    val readUpToSeq: Long get() = context.readUpToSeq
    val handledUpToSeq: Long get() = context.handledUpToSeq

    /** 外部记录的提交和内存更新与本 agent 的快照共用一把锁。 */
    internal suspend fun <T> withHistoryLock(block: suspend () -> T): T = context.withHistoryLock(block)

    internal suspend fun receive(from: String, type: AgentMessageType, content: String): AgentMessage =
        withHistoryLock {
            requireNotNull(inbox).deliver(from, type, content)
        }.also { emitEvent(AgentEvent.MessageArrived(it)) }

    private lateinit var loop: AgentLoop
    private var compactor: ContextCompactor? = null
    private var backgroundTasks: BackgroundTaskManager? = null
    private var runtimeEventTimeline: RuntimeEventTimeline? = null

    /** 实际装配给 loop 的工具列表，含启用后台任务时自动追加的 `kill_task`。 */
    lateinit var tools: List<AgentTool>
        private set

    private val closeLock = Any()
    private val closeListeners = CopyOnWriteArrayList<() -> Unit>()
    private val closeGuards = CopyOnWriteArrayList<() -> Boolean>()
    private var closeState = CloseState.OPEN
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 已开始关闭、尚未完成时为 true；供工具判断生命周期。 */
    @Volatile
    var isClosing: Boolean = false
        private set

    private enum class CloseState { OPEN, CLOSING, CLOSED }

    /** 装配子代理支持；由 [AgentRegistry] 在调用配方的工具工厂之前设置。 */
    internal fun attachSubagentSupport(
        inbox: AgentInboxTimeline?,
        subagents: SubagentManager?,
        arrivals: Flow<AgentMessage>,
    ) {
        this.inbox = inbox
        this.subagents = subagents
        this.arrivals = arrivals
    }

    /** 装配最终工具列表；由 [AgentRegistry] 在调用 [AgentSpec.systemPrompt] 之前设置。 */
    internal fun attachTools(tools: List<AgentTool>) {
        this.tools = tools
    }

    internal fun assemble(
        context: AgentContext,
        loop: AgentLoop,
        tools: List<AgentTool>,
        backgroundTasks: BackgroundTaskManager?,
        compactor: ContextCompactor?,
        runtimeEvents: RuntimeEventTimeline? = null,
    ) {
        require(context.agentId == id) {
            "Context belongs to ${context.agentId}, expected $id"
        }
        require(loop.id == id) {
            "Loop belongs to ${loop.id}, expected $id"
        }
        this.context = context
        this.loop = loop
        this.tools = tools
        this.backgroundTasks = backgroundTasks
        this.compactor = compactor
        this.runtimeEventTimeline = runtimeEvents
    }

    val state: StateFlow<AgentState> get() = loop.state

    val lastActiveAt: Instant get() = loop.lastActiveAt

    /** 最近一次推理的结构化上下文和实际请求，首次请求前及关闭后为 null。 */
    val lastRequest: AgentRequest? get() = loop.lastRequest
    val cacheUsage: AgentCacheUsage get() = loop.cacheUsage
    val maxContextTokens: Long? get() = compactor?.maxContextTokens
    val isCompacting: Boolean get() = compactor?.isCompacting == true

    internal suspend fun recentSteps() = context.recentSteps()

    internal fun activeTaskNames(): Map<Long, String> = backgroundTasks?.activeTaskNames().orEmpty()

    /** 当前仍在运行的后台任务；未启用后台任务时为空列表。 */
    val activeBackgroundTasks: List<ActiveBackgroundTask> get() = backgroundTasks?.activeTasks().orEmpty()

    /** 后台任务进入终态的事件流；未启用后台任务时为空。 */
    val backgroundTaskCompletions: Flow<BackgroundTaskRecord>
        get() = backgroundTasks?.taskCompletions ?: emptyFlow()

    /** 系统运行时事件到达流（如后台任务运行中检查、未来定时提醒等）；未装配时间线时为空。 */
    val runtimeEvents: Flow<RuntimeEvent>
        get() = runtimeEventTimeline?.arrivals ?: emptyFlow()

    /** 向本 agent 投递一条持久化运行时事件并唤醒调度器。 */
    suspend fun publishRuntimeEvent(payload: RuntimeEventPayload): RuntimeEvent =
        requireNotNull(runtimeEventTimeline) { "Agent $id has no runtime event timeline" }
            .publish(this, payload)

    /** 最近一条已完成 step 的 ID（无已完成记录或尚未加载时为 null）。 */
    val lastCompletedStepId: Long? get() = context.lastCompletedStepId

    /** 最近一条已完成 step 是否仍有 `stillWorking = true` 的工具调用等待后续跟进。 */
    val hasUnfinishedToolLoop: Boolean get() = context.hasUnfinishedToolLoop

    fun start(): Boolean = loop.start()
    internal fun start(reasons: List<RunTrigger>): Boolean = loop.start(reasons)
    internal fun emitEvent(event: AgentEvent) = loop.emitEvent(event)

    fun interrupt(): Boolean = loop.interrupt()

    /**
     * 登记一个只读运行事件监听，返回注销句柄。
     *
     * 事件不经过 [StateFlow]，每次都会同步送达，不会被状态合并吞掉；
     * 收到 [AgentEvent.RunEnded] 时 agent 已经回到 [AgentState.IDLE] 且内部生命周期锁已释放，
     * 可以直接调 [start] / [interrupt]。
     */
    fun addEventListener(listener: (AgentEvent) -> Unit): () -> Unit = loop.addEventListener(listener)

    /** 登记关闭回调；agent 第一次被关闭时调一次，先于循环关闭。 */
    fun addCloseListener(listener: () -> Unit): () -> Unit {
        synchronized(closeLock) {
            if (closeState == CloseState.OPEN) {
                closeListeners += listener
                return { closeListeners.remove(listener) }
            }
        }
        runCatching { listener() }
            .onFailure { logger.warn("Late close listener failed: agentId={}", id, it) }
        return {}
    }

    /** 登记淘汰否决条件：返回 false 就拒绝淘汰这个空闲 agent。 */
    fun addCloseGuard(guard: () -> Boolean): () -> Unit {
        closeGuards += guard
        return { closeGuards.remove(guard) }
    }

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 我们暂时取最后一轮的 assistant message 作为返回内容，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时 [RunResult.assistant] 为 null，结束原因写在 [RunResult.reason] 里。
     */
    suspend fun runAndAwait(): RunResult = loop.runAndAwait()

    /** 按统一切点恢复近期历史。 */
    suspend fun restore() = context.restore()

    /**
     * 手动压缩一次上下文并等它跑完；没配压缩策略时返回 null。
     *
     * 和自动压缩共用同一个在飞任务：正在自动压缩时就等它跑完，不会两边各压一遍。
     * 应用切点与取快照互斥，所以调用时不需要等 agent 空闲。
     */
    suspend fun compact(): CompactionOutcome? = compactor?.compactionJob(backgroundScope)?.await()

    /**
     * 关闭该 agent。
     *
     * 先阻止新运行并通知关闭回调，再关循环和后台任务，最后级联关闭子代理子树。
     * 与 [closeIfIdle] 共用同一把锁，重复关闭等第一次完成后再返回，回调只触发一次。
     */
    override fun close() {
        synchronized(closeLock) {
            if (closeState != CloseState.OPEN) return
            closeState = CloseState.CLOSING
            isClosing = true
            loop.beginClose(requireIdle = false)
            try {
                invokeCloseListeners()
                loop.finishClose()
                backgroundScope.cancel()
                backgroundTasks?.close()
                subagents?.close()
            } finally {
                closeState = CloseState.CLOSED
            }
        }
    }

    internal fun closeIfIdle(): Boolean {
        synchronized(closeLock) {
            if (closeState != CloseState.OPEN) return false
            if (!loop.beginClose(canClose = {
                    backgroundTasks?.hasActiveTasks != true &&
                        subagents?.hasActiveChildren != true &&
                        closeGuards.all { guard ->
                            runCatching { guard() }.getOrDefault(false)
                        }
                })) {
                return false
            }
            closeState = CloseState.CLOSING
            isClosing = true
            try {
                invokeCloseListeners()
                loop.finishClose()
                backgroundScope.cancel()
                backgroundTasks?.close()
                subagents?.close()
            } finally {
                closeState = CloseState.CLOSED
            }
            return true
        }
    }

    private fun invokeCloseListeners() {
        val listeners = closeListeners.toList()
        closeListeners.clear()
        for (listener in listeners) {
            runCatching { listener() }
                .onFailure { logger.warn("Close listener failed: agentId={}", id, it) }
        }
    }
}
