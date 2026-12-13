package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmMessage
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * 创建 [Agent] 时交给 [AgentRegistry.getOrCreate] 的配方。
 *
 * 配方只在不存在存活实例时用于装配 [AgentContext] 和 [AgentLoop]，注册表不保存它。
 */
data class AgentSpec(
    /** 配置里的模型名，由 [AgentRegistry] 解析为具体的 [ink.chyk.edelweiss.llm.LlmApi]。 */
    val model: String,

    /**
     * 每次 step 取快照时动态合成系统提示词。
     * TODO：调研前缀是否稳定，是否改为单次合成
     * */
    val systemPrompt: suspend () -> String = { AgentContext.DEFAULT_SYSTEM_PROMPT },

    /**
     * 每次 step 取快照时动态拼在上下文末尾的尾部提示词（不落盘、不进入 journal）。
     *
     * 返回 null 或空白时不追加；非空时以独立 `LlmMessage.User` 附在末尾，保持前方消息前缀缓存稳定。
     */
    val trailingPrompt: suspend () -> String? = { null },

    /** 外部世界提供的时间线来源；每条时间线需自行按时间非降序排列。 */
    val externalTimelines: List<ExternalTimeline> = emptyList(),

    /**
     * 上下文压缩策略；为 null 时该 agent 不压缩。
     *
     * 非 null 时要求 [persistJournal] 为 true，且所有 [externalTimelines] 都实现 [CompactableTimeline]，
     * 防止新增外部时间线忘了接游标而静默漏在上下文里。
     */
    val compaction: AgentCompactionSpec? = null,

    /**
     * 模型的上下文窗口（token 数）；为 null 时由 [AgentRegistry] 取模型配置里的值。
     *
     * 只有没配 [compaction] 的 agent 用它：这类 agent 的历史本来就不需要保留，超过窗口即视为用满，
     * 由 [AgentRegistry] 摘除。配了压缩的 agent 会一直压下去，不看这个数。
     */
    val contextWindowTokens: Long? = null,

    val tools: List<AgentTool> = emptyList(),
    val maxSteps: Int = 64,

    /** 单次工具调用返回文本的字节上限，超限时由框架做 50%/50% 头尾截断并保存完整结果。 */
    val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,

    /**
     * 允许转后台的工具在前台最多同步等待多久；
     * 为 null 时：该 agent 不启用后台任务能力（如临时识图、上下文压缩等一次性 agent）。
     * 非 null 时：启用后台任务能力。[AgentRegistry] 会为该 Agent 创建私有的 [BackgroundTaskManager] **并自动附带 `kill_task` 工具**。
     */
    val backgroundThreshold: Duration? = null,

    /**
     * 为 true 时，一段时间内不使用的话会被回收（如果采用的 AgentContext 是持久化的话可以重建）；
     * 常驻聊天 agent 保持 false。
     * */
    val evictable: Boolean = false,

    /** 为 true 时使用持久化 [PersistentStepJournal]；为 false 时使用纯内存 [TemporaryStepJournal]，不落盘。 */
    val persistJournal: Boolean = true,
) {
    init {
        require(model.isNotBlank()) { "model must not be blank" }
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
        require(backgroundThreshold == null || backgroundThreshold.isPositive()) {
            "backgroundThreshold must be positive"
        }
        require(compaction == null || persistJournal) {
            "In-memory agents (persistJournal = false) do not support compaction"
        }
        require(compaction == null || externalTimelines.all { it is CompactableTimeline }) {
            "Every external timeline of a compactable agent must implement CompactableTimeline"
        }
        require(contextWindowTokens == null || contextWindowTokens > 0) {
            "contextWindowTokens must be positive"
        }
    }
}

/** 上下文用满的现场：此刻的体积和模型的窗口，用来在日志里说清为什么拆。 */
data class ContextOverflow(
    val estimatedTokens: Long,
    val contextWindowTokens: Long,
)

/**
 * 一个 agent 的运行期实体，持有执行循环与上下文，对外提供启动、打断和状态查询。
 *
 * 内部包着 [AgentContext] 和 [AgentLoop]，外加本 agent 私有的后台任务管理器（没启用时为空）。
 * 调度器、适配器和工具都只持有这个实例，通过 [AgentRegistry] 获取和移除。
 */
class Agent(
    val id: String,
    private val context: AgentContext,
    private val loop: AgentLoop,
    private val backgroundTasks: BackgroundTaskManager? = null,
    val evictable: Boolean = false,
    /** 上下文用满、agent 决定停下时调用；[AgentRegistry] 用它把这个 agent 从注册表摘出。 */
    private val onContextOverflow: (ContextOverflow) -> Unit = {},
) : AutoCloseable {
    init {
        require(id.isNotBlank()) { "agentId must not be blank" }
        require(context.agentId == id) {
            "Context belongs to ${context.agentId}, expected $id"
        }
        require(loop.id == id) {
            "Loop belongs to ${loop.id}, expected $id"
        }
    }

    val state: StateFlow<AgentState> get() = loop.state

    val lastActiveAt: Instant get() = loop.lastActiveAt

    /** 实际装配给 loop 的工具列表，含启用后台任务时自动追加的 `kill_task`。 */
    val tools: List<AgentTool> get() = loop.tools

    /** 当前仍在运行的后台任务；未启用后台任务时为空列表。 */
    val activeBackgroundTasks: List<ActiveBackgroundTask> get() = backgroundTasks?.activeTasks().orEmpty()

    /** 后台任务进入终态的事件流；未启用后台任务时为空。 */
    val backgroundTaskCompletions: Flow<BackgroundTaskRecord>
        get() = backgroundTasks?.taskCompletions ?: emptyFlow()

    /** 最近一条已完成 step 的 ID（无已完成记录或尚未加载时为 null）。 */
    val lastCompletedStepId: Long? get() = context.lastCompletedStepId

    /** 最近一条已完成 step 是否仍有 `stillWorking = true` 的工具调用等待后续跟进。 */
    val hasUnfinishedToolLoop: Boolean get() = context.hasUnfinishedToolLoop

    /** 上下文用满的现场；不为 null 表示这个 agent 已经停下、不再接受新的运行。 */
    val overflow: ContextOverflow? get() = loop.overflow

    fun start(): Boolean = loop.start()

    fun interrupt(): Boolean = loop.interrupt()

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 我们暂时取最后一轮的 assistant message 作为返回值，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时返回 null，具体错误记录在日志里。
     */
    suspend fun runAndAwait(): LlmMessage.Assistant? = loop.runAndAwait()

    /** 幂等的冷启动恢复：加载压缩检查点并分发给各时间线，再恢复 step journal。 */
    suspend fun restore() = context.restore()

    /**
     * 关闭该 agent。
     *
     * 先关执行循环阻止新 run 与新的工具调用，再关后台任务等进程树退出。
     * （后台任务自身有独立作用域，不会随 run 结束被取消，所以必须在这里显式关闭。）
     */
    override fun close() {
        loop.close()
        backgroundTasks?.close()
    }

    internal fun closeIfIdle(): Boolean {
        if (!loop.closeIfIdle { backgroundTasks?.hasActiveTasks != true }) return false
        backgroundTasks?.close()
        return true
    }
}
