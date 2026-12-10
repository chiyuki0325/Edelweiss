package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmMessage
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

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
    val externalTimelines: List<suspend () -> List<TimedEntry>> = emptyList(),

    val tools: List<AgentTool> = emptyList(),
    val maxSteps: Int = 64,

    /** 单次工具调用返回文本的字节上限，超限时由框架做 50%/50% 头尾截断并保存完整结果。 */
    val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,

    /**
     * 允许转后台的工具在前台最多同步等待多久；为 null 时该 agent 不启用自动转后台
     * （如临时识图、上下文压缩等一次性 agent）。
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
    }
}

/**
 * agent 对外的唯一句柄，内部包装 [AgentContext] 和 [AgentLoop]。
 *
 * 调度器、适配器和工具都只持有这个句柄，通过 [AgentRegistry] 获取和移除。
 */
class Agent(
    val id: String,
    private val context: AgentContext,
    private val loop: AgentLoop,
    val evictable: Boolean = false,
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

    val runCompletions: SharedFlow<StepCompletion> get() = loop.runCompletions

    val lastActiveAt: Instant get() = loop.lastActiveAt

    /** 最近一条已完成 step 的 ID（无已完成记录或尚未加载时为 null）。 */
    val lastCompletedStepId: Long? get() = context.lastCompletedStepId

    /** 最近一条已完成 step 是否仍有 `stillWorking = true` 的工具调用等待后续跟进。 */
    val hasUnfinishedToolLoop: Boolean get() = context.hasUnfinishedToolLoop

    fun start(): Boolean = loop.start()

    fun interrupt(): Boolean = loop.interrupt()

    /**
     * 启动一次运行并等待本次运行结束。
     *
     * 我们暂时取最后一轮的 assistant message 作为返回值，以后有需求再设计专门的返回工具。
     * 运行出错或被打断时返回 null，具体错误记录在日志里。
     */
    suspend fun runAndAwait(): LlmMessage.Assistant? = loop.runAndAwait()

    /** 将新落盘的压缩检查点应用到上下文与内存 journal，下一次 snapshot 生效。 */
    suspend fun applyCompaction(checkpoint: CompactionCheckpoint) = context.applyCompaction(checkpoint)

    override fun close() = loop.close()

    internal fun closeIfIdle(): Boolean = loop.closeIfIdle()
}
