package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * 一个长期存在的代理执行循环。
 *
 * 聊天、图片识别都使用同一个类，没有 AgentKind，也没有子类。差别只在它绑定的
 * [AgentContext]（外部世界来源和 journal）以及创建时装配的 [tools]。
 *
 * 执行由自己管理：协程作用域和当前 Job 是私有字段。对外只暴露 [state]、[start] 和 [interrupt]。
 * 状态只有 IDLE / RUNNING，没有「turn」：调度器把 loop 拨到 RUNNING 后，它自己连续跑 step，
 * 直到模型不再要求继续，或达到 [maxSteps]；期间外部消息随时可以进入下一次 snapshot。
 *
 * step 是模型调用边界。每个 step 结束时，assistant 消息和工具调用/工具结果会作为一个原子单位
 * 写进 [AgentContext]；工具执行期间到达的外部消息时间戳更晚，会排在这个 step 之后。
 */
class AgentLoop(
    val id: String,
    val parentId: String? = null,
    private val context: AgentContext,
    private val llm: LlmApi,
    private val tools: List<AgentTool>,
    private val maxSteps: Int = 16,
) {
    init {
        require(context.agentId == id) {
            "Context belongs to ${context.agentId}, expected $id"
        }
        require(maxSteps > 0) { "maxSteps must be positive" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var run: Job? = null

    private val _state = MutableStateFlow<AgentState>(AgentState.IDLE)

    /** 外部能看到的唯一执行状态。调度器订阅它，在回到 IDLE 时重新判断。 */
    val state: StateFlow<AgentState> = _state.asStateFlow()

    /**
     * 请求开始执行。只有处于空闲时才会成功，返回 false 表示已经在跑。
     *
     * IDLE -> RUNNING 的切换和协程启动都在这里完成；协程收尾时自己把状态改回 IDLE。
     */
    fun start(): Boolean {
        if (!_state.compareAndSet(AgentState.IDLE, AgentState.RUNNING)) return false
        run = scope.launch {
            try {
                runLoop()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.error("Agent loop failed: agentId={}", id, error)
            } finally {
                run = null
                _state.value = AgentState.IDLE
            }
        }
        return true
    }

    /** 请求结束当前执行；RUNNING -> IDLE 仍由执行协程自己完成。 */
    fun interrupt() {
        run?.cancel()
    }

    private suspend fun runLoop() {
        val toolsByName = tools.associateBy { it.definition.name }
        var stepCount = 0
        while (stepCount < maxSteps) {
            currentCoroutineContext().ensureActive()

            val snapshot = context.snapshot()
            val result = requestCompletion(snapshot)
            val assistant = result.content
            val toolCalls = assistant.filterIsInstance<LlmOutputContent.ToolCall>()

            // 模型没有要求调用工具：落一个完整的空结果 step，然后结束本次 RUNNING。
            if (toolCalls.isEmpty()) {
                val step = context.beginStep(snapshot, llm.config.model, assistant, result.usage)
                context.completeStep(step, emptyList())
                return
            }

            // 工具执行前先把 assistant/toolCall 落成 PENDING，保证工具副作用有对应的意图记录。
            val step = context.beginStep(snapshot, llm.config.model, assistant, result.usage)
            val toolResults = try {
                executeTools(toolCalls, toolsByName)
            } catch (error: CancellationException) {
                runCatching { context.abortStep(step) }
                throw error
            }
            context.completeStep(step, toolResults)
            stepCount++

            if (toolResults.none { it.stillWorking }) return
        }

        // TODO: 达到 maxSteps 且还有 stillWorking 的工具时，应由调度器在本轮结束后再次拉起，
        // 或者在这里显式 wake；当前先让它回到 IDLE，交给下一次外部事件。
        logger.warn(
            "Agent loop reached maxSteps without settling: agentId={} maxSteps={}",
            id,
            maxSteps,
        )
    }

    /**
     * TODO(ToolChoice): 协议层目前只会把 FORCE / NONE 写进请求。
     * LOCAL_FORCE / LOCAL_NONE 需要在这里用提示词约束工具选择，并在模型没有按规则调用时本地重试。
     */
    private suspend fun requestCompletion(snapshot: AgentContext.Snapshot): LlmResult {
        val call = LlmCall(
            messages = snapshot.messages,
            system = snapshot.system,
            tools = tools.map { it.definition },
        )
        return llm.execute(call)
            .filterIsInstance<LlmEvent.Completed>()
            .first()
            .result
    }

    /**
     * 按模型返回的顺序串行执行工具。
     *
     * 工具本身是 suspend 函数，之后可以按 lane 并行化；当前先保证结果顺序和工具调用顺序一致，
     * 这样 journal 里的 assistant/toolResult 始终配对且稳定。
     */
    private suspend fun executeTools(
        calls: List<LlmOutputContent.ToolCall>,
        toolsByName: Map<String, AgentTool>,
    ): List<StepEntry.ToolResult> {
        val results = ArrayList<StepEntry.ToolResult>(calls.size)
        for (call in calls) {
            currentCoroutineContext().ensureActive()
            val tool = toolsByName[call.name]
            if (tool == null) {
                results += StepEntry.ToolResult(
                    callId = call.callId,
                    content = listOf(LlmInputContent.Text("Unknown tool: ${call.name}")),
                    stillWorking = true,
                )
                continue
            }

            val outcome = try {
                tool.execute(call.arguments)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn(
                    "Tool execution failed: agentId={} tool={} callId={}",
                    id,
                    call.name,
                    call.callId,
                    error,
                )
                ToolOutcome(
                    content = listOf(
                        LlmInputContent.Text(
                            "Tool ${call.name} failed: ${error.message ?: error::class.simpleName}",
                        ),
                    ),
                    stillWorking = true,
                )
            }
            results += StepEntry.ToolResult(
                callId = call.callId,
                content = outcome.content,
                stillWorking = outcome.stillWorking,
            )
        }
        return results
    }
}

enum class AgentState {
    /** 没有正在执行，可以被调度器拉起。 */
    IDLE,

    /** 正在执行 step 循环；调度器看到这个状态不会重复启动。 */
    RUNNING,
}
