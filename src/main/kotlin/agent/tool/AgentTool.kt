package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmTool
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 装配给 AgentLoop 的工具契约。
 *
 * 工具不是 AgentLoop 的固定能力，而是创建时的参数：聊天 agent 装配发消息等工具，
 * 视觉识图等纯模型循环可以一个工具都不装。[name]、[description]、[parameters] 由 AgentLoop
 * 在发起模型请求时转换为协议层的 [LlmTool]；[validate] 在调度前校验入参，[execute] 执行调用。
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
    val backgroundPolicy: ToolBackgroundPolicy
        get() = ToolBackgroundPolicy.Disabled

    /**
     * 在真正调度执行前校验模型传入的参数。
     *
     * 返回空列表表示通过；非空列表表示错误明细，AgentLoop 会直接把错误作为工具结果返还模型，
     * 不再进入 [execute]。
     */
    fun validate(arguments: JsonElement): List<String> = emptyList()

    suspend fun execute(arguments: JsonElement): ToolOutcome
}

internal const val BACKGROUND_INTENTION_FIELD = "intention"

private val BACKGROUND_INTENTION_SCHEMA: JsonObject = buildJsonObject {
    put("type", "string")
    put(
        "description",
        "Optional brief description of what this call is doing (shown in background task status if it runs in the background).",
    )
}

/**
 * 将 [AgentTool] 转为发往模型协议层的 [LlmTool]。
 *
 * 允许转后台的工具由框架统一在 schema 末尾追加可选的 `intention` 字段，
 * 让所有慢工具共享一致的意图说明入口，各工具自身的入参模型不需要重复声明它。
 */
internal fun AgentTool.toLlmTool(): LlmTool = LlmTool(
    name = name,
    parameters = if (backgroundPolicy is ToolBackgroundPolicy.Enabled) {
        appendOptionalIntentionProperty(parameters)
    } else {
        parameters
    },
    description = description,
)

private fun appendOptionalIntentionProperty(schema: JsonObject): JsonObject {
    val existingProps = schema["properties"] as? JsonObject ?: return schema
    if (BACKGROUND_INTENTION_FIELD in existingProps) return schema
    val updatedProps = buildJsonObject {
        for ((key, value) in existingProps) {
            put(key, value)
        }
        put(BACKGROUND_INTENTION_FIELD, BACKGROUND_INTENTION_SCHEMA)
    }
    return buildJsonObject {
        for ((key, value) in schema) {
            if (key == "properties") {
                put(key, updatedProps)
            } else {
                put(key, value)
            }
        }
    }
}

/**
 * 从模型传入的工具参数中提取框架注入的 `intention` 字段并剥离，避免干扰严格入参校验。
 */
internal fun extractAndStripIntention(arguments: JsonElement): Pair<String?, JsonElement> {
    val obj = arguments as? JsonObject ?: return null to arguments
    val raw = obj[BACKGROUND_INTENTION_FIELD] ?: return null to arguments
    val intention = (raw as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val stripped = JsonObject(obj.filterKeys { it != BACKGROUND_INTENTION_FIELD })
    return intention to stripped
}

/**
 * 同一个模型 step 内工具的并发策略。
 *
 * `PRELUDE` 会先于其余泳道按模型写出顺序执行完毕，随后 `SERIAL` 与 `PARALLEL` 并发启动；
 * `SERIAL` 和 `PARALLEL` 之间不保证先后，需要顺序的调用由模型在下一个 step 发起。
 * 最终写回 journal 的工具结果始终按模型输出的原始顺序排列。
 */
enum class ToolExecutionLane {
    /** 本 step 内最先按模型写出顺序执行完毕，供后续泳道看到它改写的运行期状态（如 enter_focus）。 */
    PRELUDE,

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

/**
 * 声明单个工具是否允许在前台等待超时后自动转入后台运行。
 *
 * 等待阈值由会话配置 `chat.tools.backgroundThresholdSec` 统一控制，不设总超时上限；
 * [Enabled.defaultIntention] 在模型未填写框架注入的可选 `intention` 字段时提供兜底摘要。
 */
sealed interface ToolBackgroundPolicy {
    data object Disabled : ToolBackgroundPolicy

    data class Enabled(
        val defaultIntention: (JsonElement) -> String? = { null },
    ) : ToolBackgroundPolicy
}

/**
 * 单个工具执行完后，对当前 step 是否继续进入下一轮模型调用的表态。
 *
 * - [CONTINUE]：产出了需要模型查看的新信息或显式要求继续（如同步工具结果、`send_message(still_working=true)`、报错）。
 * - [STOP]：本工具已收尾或转入后台挂起，不要求立刻继续（如 `stay_silent`、`send_message(still_working=false)`、转后台结果）。
 * - [DEFER]：只切换前置运行态（如 `enter_focus`），不主导本 step 是否继续；
 *   同 step 存在其他工具时服从它们的结果，整步只有 [DEFER] 工具时才继续下一步。
 */
enum class ToolContinuation {
    CONTINUE,
    STOP,
    DEFER,
}

/**
 * 一次工具执行的返回值。
 *
 * [continuation] 表达本工具对当前 step 结束后是否继续进入下一轮模型调用的意图；
 * 布尔构造与 [stillWorking] 保留给只需明确继续或停止的常规工具使用。
 */
data class ToolOutcome(
    val content: List<LlmInputContent>,
    val continuation: ToolContinuation = ToolContinuation.STOP,
    val isError: Boolean = false,
) {
    /** 本工具是否显式要求继续下一步；[ToolContinuation.DEFER] 由 AgentLoop 在整步结算时统一展开。 */
    val stillWorking: Boolean get() = continuation == ToolContinuation.CONTINUE

    constructor(
        content: List<LlmInputContent>,
        stillWorking: Boolean,
        isError: Boolean = false,
    ) : this(
        content = content,
        continuation = if (stillWorking) ToolContinuation.CONTINUE else ToolContinuation.STOP,
        isError = isError,
    )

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

        fun text(
            text: String,
            continuation: ToolContinuation,
            isError: Boolean = false,
        ): ToolOutcome = ToolOutcome(
            content = listOf(LlmInputContent.Text(text)),
            continuation = continuation,
            isError = isError,
        )

        fun json(
            element: JsonElement,
            stillWorking: Boolean = true,
            isError: Boolean = false,
        ): ToolOutcome = text(
            text = element.toString(),
            stillWorking = stillWorking,
            isError = isError,
        )

        fun json(
            element: JsonElement,
            continuation: ToolContinuation,
            isError: Boolean = false,
        ): ToolOutcome = text(
            text = element.toString(),
            continuation = continuation,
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
