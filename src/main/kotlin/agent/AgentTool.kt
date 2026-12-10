package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmTool
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 装配给 AgentLoop 的工具契约。
 *
 * 工具不是 AgentLoop 的固定能力，而是创建时的参数：聊天代理装配发消息等工具，
 * 视觉识图等纯模型循环可以一个工具都不装。[name]、[description]、[parameters] 由 AgentLoop
 * 在发起模型请求时转换为协议层的 [LlmTool]；[validate] 在调度前校验入参，[execute] 执行调用。
 */
interface AgentTool {
    val name: String

    val description: String?
        get() = null

    val parameters: JsonObject

    /** 单 step 内的并发泳道与写入屏障策略，默认落到最安全的 [ToolExecutionLane.SERIAL]。 */
    val executionPolicy: ToolExecutionPolicy
        get() = ToolExecutionPolicy.SERIAL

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

    suspend fun execute(
        arguments: JsonElement,
        context: ToolExecutionContext,
    ): ToolOutcome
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
 * 单次工具调用的运行时上下文。
 *
 * [outputMaxBytes] 透传当前 Agent 的统一输出字节上限，供需要提前做语义化裁剪或分页的工具
 * 与框架兜底层共用同一把尺子；[taskProgress] 仅在工具经由 [BackgroundTaskManager] 执行时非空，
 * 供长时工具上报运行摘要与输出文件路径。
 */
data class ToolExecutionContext(
    val agentId: String,
    val callId: String,
    val outputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,
    val taskProgress: ToolTaskProgress? = null,
)

/**
 * 同一个模型 step 内工具的并发泳道。
 *
 * 一个 step 里的多个工具调用会先跑完 [PRELUDE]，再并行启动其余四条泳道；
 * 最终写回 journal 的工具结果仍按模型输出的原始顺序排列。
 */
enum class ToolExecutionLane {
    /** 同 step 最先串行执行，全部结束后才放行其余泳道（如 enter_focus）。 */
    PRELUDE,

    /** 泳道内可并发执行的只读工具（如 web_search、web_fetch、read_image、stay_silent、sleep）。 */
    READONLY,

    /** 泳道内串行执行的写入类工具（如 bash、download_file），为其他泳道提供写入完成屏障。 */
    WRITER,

    /** 泳道内串行执行的发消息类工具（如 send_message、react_message），保持聊天消息顺序。 */
    MESSAGE,

    /** 默认安全泳道，泳道内串行执行。 */
    SERIAL,
}

/**
 * 单个工具在 step 内的调度策略。
 *
 * [waitForWriters] 为 true 时，该次调用会等待同 step 内所有 [ToolExecutionLane.WRITER] 全部结束后再开始，
 * 例如带工作区附件的发消息、或读取工作区本地图片的工具。
 */
data class ToolExecutionPolicy(
    val lane: ToolExecutionLane = ToolExecutionLane.SERIAL,
    val waitForWriters: (JsonElement) -> Boolean = { false },
) {
    companion object {
        val PRELUDE = ToolExecutionPolicy(ToolExecutionLane.PRELUDE)
        val READONLY = ToolExecutionPolicy(ToolExecutionLane.READONLY)
        val WRITER = ToolExecutionPolicy(ToolExecutionLane.WRITER)
        val MESSAGE = ToolExecutionPolicy(ToolExecutionLane.MESSAGE)
        val SERIAL = ToolExecutionPolicy(ToolExecutionLane.SERIAL)
    }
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
 * 一次工具执行的返回值。
 *
 * [stillWorking] 为 true 表示模型还需要继续调用模型或工具，AgentLoop 不应在当前 step 后停下。
 */
data class ToolOutcome(
    val content: List<LlmInputContent>,
    val stillWorking: Boolean = false,
    val isError: Boolean = false,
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
        ): ToolOutcome = text(
            text = element.toString(),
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
