package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmTool
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 装配给 AgentLoop 的工具契约。
 *
 * 工具不是 AgentLoop 的固定能力，而是创建时的参数：聊天 agent 装配发消息等工具，
 * 视觉识图等纯模型循环可以一个工具都不装。[name]、[description]、[parameters] 由 AgentLoop
 * 在发起模型请求时转换为协议层的 [LlmTool]；[prepare] 在调度前校验并拆分入参，[execute] 执行调用。
 */
interface AgentTool {
    val name: String

    val description: String?
        get() = null

    val parameters: JsonObject

    /** 单 step 内的并发策略，默认落到 [ToolExecutionLane.SERIAL]。 */
    val lane: ToolExecutionLane
        get() = ToolExecutionLane.SERIAL

    /** 崩溃后恢复 PENDING step 时的处理策略，默认不自动重跑。 */
    val recoveryPolicy: ToolRecoveryPolicy
        get() = ToolRecoveryPolicy.FAIL_ON_RECOVERY

    /**
     * 是否允许在前台等待超时后自动转入后台任务。
     *
     * 默认关闭，避免 `send_message`、`react_message` 等有外部副作用或控制流工具在慢网络下意外转后台。
     */
    val backgroundable: Boolean get() = false

    /** 准备阶段只拆分和校验参数。整批准备完成后才允许执行。 */
    fun prepare(arguments: JsonElement): ToolPreparation = ToolPreparation.Ready(arguments)

    suspend fun execute(arguments: JsonElement, metadata: JsonObject = EMPTY_METADATA): ToolOutcome
}

internal fun AgentTool.toLlmTool(): LlmTool = LlmTool(
    name = name,
    parameters = parameters,
    description = description,
)

/**
 * 同一个模型 step 内工具的并发策略。
 *
 * `SERIAL` 和 `PARALLEL` 之间不保证先后，需要顺序的调用由模型在下一个 step 发起。
 * 最终写回 journal 的工具结果始终按模型输出的原始顺序排列。
 */
enum class ToolExecutionLane {
    /** 按模型写出的顺序逐个执行（如 send_message、react_message、sleep）。 */
    SERIAL,

    /** 并发执行，同时在跑的数量受 agent 的并发上限约束（如 bash、web_search、web_fetch）。 */
    PARALLEL,
}


/**
 * 进程中断后恢复 PENDING step 时，单个工具的恢复策略。
 *
 * 恢复流程本身尚未接入 journal；这里先固定策略字段，避免后续具体工具补齐后再大面积改接口。
 */
enum class ToolRecoveryPolicy {
    /** 存在外部副作用或无法判重，恢复时不重跑，直接回填中断失败结果交给模型决定。 */
    FAIL_ON_RECOVERY,

    /** 无外部副作用或幂等，恢复时允许安全重跑。 */
    RETRYABLE,
}

internal val EMPTY_METADATA = JsonObject(emptyMap())

sealed interface ToolPreparation {
    data class Ready(
        val arguments: JsonElement,
        val metadata: JsonObject = EMPTY_METADATA,
    ) : ToolPreparation

    data class Rejected(val errors: List<String>) : ToolPreparation
}

data class ToolOutcome(
    val content: List<LlmInputContent>,
    val stillWorking: Boolean = false,
    val isError: Boolean = false,
    /** 仅供 stepExt 汇总，不会拼入工具结果正文。 */
    val ext: JsonObject? = null,
) {
    companion object {
        fun text(
            text: String,
            stillWorking: Boolean = true,
            isError: Boolean = false,
        ): ToolOutcome = ToolOutcome(
            content = listOf(LlmInputContent.Text(text)),
            stillWorking = stillWorking,
            isError = isError,
        )

        fun json(
            element: JsonElement,
            stillWorking: Boolean = true,
            isError: Boolean = false,
            ext: JsonObject? = null,
        ): ToolOutcome = ToolOutcome(
            content = listOf(LlmInputContent.Text(element.toString())),
            ext = ext,
            stillWorking = stillWorking,
            isError = isError,
        )

        fun error(
            message: String,
            stillWorking: Boolean = true,
        ): ToolOutcome = json(
            element = buildJsonObject { put("error", message) },
            stillWorking = stillWorking,
            isError = true,
        )
    }
}
