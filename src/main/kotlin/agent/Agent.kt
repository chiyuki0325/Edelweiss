package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.background.ActiveBackgroundTask
import ink.chyk.edelweiss.agent.background.BackgroundTaskHeartbeatConfig
import ink.chyk.edelweiss.agent.background.BackgroundTaskManager
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.events.RuntimeEvent
import ink.chyk.edelweiss.agent.events.RuntimeEventPayload
import ink.chyk.edelweiss.agent.events.RuntimeEventPublisher
import ink.chyk.edelweiss.agent.persistence.EventObservation
import ink.chyk.edelweiss.agent.session.ItemRenderer
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.subagent.AgentMailboxStore
import ink.chyk.edelweiss.agent.subagent.AgentMailbox
import ink.chyk.edelweiss.agent.subagent.AgentMessage
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.agent.subagent.SubagentManager
import ink.chyk.edelweiss.agent.subagent.SubagentSpec
import ink.chyk.edelweiss.agent.tool.AgentTool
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
 * 配方只在不存在存活实例时用于装配 [Session] 和 [AgentLoop]，注册表不保存它。
 * 配方里交给 agent 的每个回调都收 [Agent]，由 [AgentRegistry] 在建壳之后调用。
 */
data class AgentSpec(
    /** 配置里的模型名，由 [AgentRegistry] 解析为具体的 [ink.chyk.edelweiss.llm.LlmApi]。 */
    val model: String,

    /** 发起这个 agent 的 chat；它的模型用量都记在这个 chat 名下。 */
    val chatId: String,

    /** 装配时渲染一次的系统提示词；整个 agent 生命周期内保持不变。 */
    val systemPrompt: (Agent) -> String = {
        "You are Edelweiss, an assistant participating in a chat. Use the available tools when they are necessary."
    },
    /** 返回允许写进模型上下文的 XML 片段，默认不展示工作元数据。 */
    val renderWorkMetadata: WorkMetadataRenderer = { "" },
    /** 在尚无结果的工具调用全部补齐后接收新输入。 */
    val observe: ObservationSource? = null,
    val itemRenderer: ItemRenderer? = null,
    /** 仅在本步请求末尾展示，既不写入 Session，也不交给摘要模型。 */
    val trailingPrompt: ((List<RunTrigger>, Instant) -> String)? = null,
    val compaction: AgentCompactionSpec? = null,

    /** 模型的物理上下文窗口，默认沿用模型配置。 */
    val contextWindowTokens: Long? = null,

    val tools: (Agent) -> List<AgentTool> = { emptyList() },
    val maxSteps: Int = 64,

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
     * 为 true 时，一段时间内不使用的话会被回收（如果采用的 Session 是持久化的话可以重建）；
     * 常驻聊天 agent 保持 false。
     * */
    val evictable: Boolean = false,

    val persistent: Boolean = true,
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
        require(contextWindowTokens == null || contextWindowTokens > 0) {
            "contextWindowTokens must be positive"
        }
        require(subagents == null || persistent) {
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
 * 把壳交给配方里的工具工厂和 hook 工厂，再建 [Session] 和 [AgentLoop]，最后用 [assemble] 补上。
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
    private val retire: (Agent) -> Unit = { it.close() },
) : AutoCloseable {
    init {
        require(id.isNotBlank()) { "agentId must not be blank" }
    }

    /** 同一个 [id] 被淘汰后重建时，新旧实例各有自己的标识。 */
    val instanceId = UUID.randomUUID().toString()
    val chatId = spec.chatId
    val kind = spec.kind
    val model = spec.model
    val persistent = spec.persistent
    val maxContextTokens = spec.compaction?.maxContextTokens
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

    /** 收件箱存储。 */
    var inbox: AgentMailboxStore? = null
        private set

    /** 子代理发来的新消息，replay = 0；没有子代理时为空。 */
    var arrivals: Flow<AgentMessage> = emptyFlow()
        private set

    lateinit var session: Session
        private set

    internal var eventSources: List<EventObservation<*>> = emptyList()
        private set
    private var incomingMail: EventObservation<AgentMessage>? = null

    internal fun mountEvents(
        runtime: EventObservation<RuntimeEvent>,
        background: EventObservation<BackgroundTaskRecord>?,
        mail: EventObservation<AgentMessage>?,
    ) {
        eventSources = listOfNotNull(runtime, background, mail)
        incomingMail = mail
        for (source in eventSources) mountObservation(source.name, source)
    }

    internal fun mailArrived(message: AgentMessage) {
        emitEvent(AgentEvent.MessageArrived(message))
        incomingMail?.notifyArrival(message)
    }

    internal suspend fun receive(from: String, type: AgentMessageType, content: String): AgentMessage =
        requireNotNull(inbox).insert(from, id, type, content).also(::mailArrived)

    private lateinit var loop: AgentLoop
    private var backgroundTasks: BackgroundTaskManager? = null
    private var runtimePublisher: RuntimeEventPublisher? = null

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
        inbox: AgentMailboxStore?,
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
        session: Session,
        loop: AgentLoop,
        tools: List<AgentTool>,
        backgroundTasks: BackgroundTaskManager?,
        runtimeEvents: RuntimeEventPublisher? = null,
    ) {
        require(session.agentId == id) {
            "Session belongs to ${session.agentId}, expected $id"
        }
        require(loop.id == id) {
            "Loop belongs to ${loop.id}, expected $id"
        }
        this.session = session
        this.loop = loop
        this.tools = tools
        this.backgroundTasks = backgroundTasks
        this.runtimePublisher = runtimeEvents
    }

    internal val requests get() = loop.requests

    /** 禁止新运行，当前运行完成结算后关闭。空闲时立即关闭。 */
    fun requestClose() {
        synchronized(closeLock) {
            if (isClosing) return
            isClosing = true
            loop.closeAfterRun { retire(this) }
        }
    }

    val state: StateFlow<AgentState> get() = loop.state

    val lastActiveAt: Instant get() = loop.lastActiveAt

    /** 最近一次推理的结构化上下文和实际请求，首次请求前及关闭后为 null。 */
    val lastRequest: AgentRequest? get() = loop.lastRequest
    val cacheUsage: AgentCacheUsage get() = loop.cacheUsage

    internal fun activeTaskNames(): Map<Long, String> = backgroundTasks?.activeTaskNames().orEmpty()

    /** 当前仍在运行的后台任务；未启用后台任务时为空列表。 */
    val activeBackgroundTasks: List<ActiveBackgroundTask> get() = backgroundTasks?.activeTasks().orEmpty()

    /** 后台任务进入终态的事件流；未启用后台任务时为空。 */
    val backgroundTaskCompletions: Flow<BackgroundTaskRecord>
        get() = backgroundTasks?.taskCompletions ?: emptyFlow()

    /** 系统运行时事件到达流（如后台任务运行中检查、未来定时提醒等）；未装配发布器时为空。 */
    val runtimeEvents: Flow<RuntimeEvent>
        get() = runtimePublisher?.arrivals ?: emptyFlow()

    /** 向本 agent 投递一条持久化运行时事件并唤醒调度器。 */
    suspend fun publishRuntimeEvent(payload: RuntimeEventPayload): RuntimeEvent =
        requireNotNull(runtimePublisher) { "Agent $id has no runtime event publisher" }
            .publish(payload)

    fun start(): Boolean = loop.start()
    internal fun start(reasons: List<RunTrigger>, next: (List<RunTrigger>) -> List<RunTrigger>) =
        loop.startScheduled(reasons, next)

    fun mountObservation(name: String, source: ObservationSource): AutoCloseable {
        check(!isClosing) { "Agent $id is closing" }
        return loop.sources.mount(name, source)
    }

    fun unmountObservation(name: String): Boolean = loop.sources.unmount(name)

    internal fun observing(name: String, source: ObservationSource) = loop.sources.mounted(name, source)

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
     * 我们暂时取最后一轮的模型输出 作为返回内容，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时 [RunResult.output] 为 null，结束原因写在 [RunResult.reason] 里。
     */
    suspend fun runAndAwait(): RunResult = loop.runAndAwait()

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
