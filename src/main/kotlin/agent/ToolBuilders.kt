package ink.chyk.edelweiss.agent

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * 默认工具入参解码器：对模型偶发多传的未知字段和显式 null 保持宽容，
 * 避免因轻微格式偏差中断工具调用。
 */
val DefaultToolJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

/**
 * 用强类型入参构造 [AgentTool]，通过 `reified Args` 自动推导序列化器。
 *
 * 适用于绝大多数有结构化参数的工具，[validate]、[waitForWriters] 与 [execute] 均直接拿到解码后的 [Args]。
 */
inline fun <reified Args> typedTool(
    name: String,
    parameters: JsonObject,
    description: String? = null,
    lane: ToolExecutionLane = ToolExecutionLane.SERIAL,
    recoveryPolicy: ToolRecoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    backgroundable: Boolean = false,
    noinline defaultIntention: (Args) -> String? = { null },
    json: Json = DefaultToolJson,
    noinline waitForWriters: (Args) -> Boolean = { false },
    noinline validate: (Args) -> List<String> = { emptyList() },
    noinline execute: suspend (args: Args, context: ToolExecutionContext) -> ToolOutcome,
): AgentTool = typedTool(
    name = name,
    parameters = parameters,
    serializer = serializer<Args>(),
    description = description,
    lane = lane,
    recoveryPolicy = recoveryPolicy,
    backgroundable = backgroundable,
    defaultIntention = defaultIntention,
    json = json,
    waitForWriters = waitForWriters,
    validate = validate,
    execute = execute,
)

fun <Args> typedTool(
    name: String,
    parameters: JsonObject,
    serializer: KSerializer<Args>,
    description: String? = null,
    lane: ToolExecutionLane = ToolExecutionLane.SERIAL,
    recoveryPolicy: ToolRecoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    backgroundable: Boolean = false,
    defaultIntention: (Args) -> String? = { null },
    json: Json = DefaultToolJson,
    waitForWriters: (Args) -> Boolean = { false },
    validate: (Args) -> List<String> = { emptyList() },
    execute: suspend (args: Args, context: ToolExecutionContext) -> ToolOutcome,
): AgentTool = TypedAgentTool(
    name = name,
    description = description,
    parameters = parameters,
    serializer = serializer,
    lane = lane,
    recoveryPolicy = recoveryPolicy,
    backgroundable = backgroundable,
    defaultIntentionProvider = defaultIntention,
    json = json,
    waitForWritersPredicate = waitForWriters,
    validateArgs = validate,
    handler = execute,
)

/** 构造无参或直接操作原始 [JsonElement] 入参的 [AgentTool]。 */
fun agentTool(
    name: String,
    description: String? = null,
    parameters: JsonObject = objectSchema(),
    lane: ToolExecutionLane = ToolExecutionLane.SERIAL,
    waitForWriters: (JsonElement) -> Boolean = { false },
    recoveryPolicy: ToolRecoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    backgroundPolicy: ToolBackgroundPolicy = ToolBackgroundPolicy.Disabled,
    validate: (JsonElement) -> List<String> = { emptyList() },
    execute: suspend (arguments: JsonElement, context: ToolExecutionContext) -> ToolOutcome,
): AgentTool = object : AgentTool {
    override val name: String = name
    override val description: String? = description
    override val parameters: JsonObject = parameters
    override val executionPolicy: ToolExecutionPolicy = ToolExecutionPolicy(lane, waitForWriters)
    override val recoveryPolicy: ToolRecoveryPolicy = recoveryPolicy
    override val backgroundPolicy: ToolBackgroundPolicy = backgroundPolicy

    override fun validate(arguments: JsonElement): List<String> = validate(arguments)

    override suspend fun execute(
        arguments: JsonElement,
        context: ToolExecutionContext,
    ): ToolOutcome = execute(arguments, context)
}

private class TypedAgentTool<Args>(
    override val name: String,
    override val description: String?,
    override val parameters: JsonObject,
    private val serializer: KSerializer<Args>,
    lane: ToolExecutionLane,
    override val recoveryPolicy: ToolRecoveryPolicy,
    backgroundable: Boolean,
    private val defaultIntentionProvider: (Args) -> String?,
    private val json: Json,
    private val waitForWritersPredicate: (Args) -> Boolean,
    private val validateArgs: (Args) -> List<String>,
    private val handler: suspend (args: Args, context: ToolExecutionContext) -> ToolOutcome,
) : AgentTool {
    override val backgroundPolicy: ToolBackgroundPolicy = if (backgroundable) {
        ToolBackgroundPolicy.Enabled(
            defaultIntention = { raw ->
                when (val decoded = decodeOrError(raw)) {
                    is DecodeResult.Success -> defaultIntentionProvider(decoded.value)
                    is DecodeResult.Failure -> null
                }
            },
        )
    } else {
        ToolBackgroundPolicy.Disabled
    }
    override val executionPolicy: ToolExecutionPolicy = ToolExecutionPolicy(
        lane = lane,
        waitForWriters = { raw ->
            when (val decoded = decodeOrError(raw)) {
                is DecodeResult.Success -> waitForWritersPredicate(decoded.value)
                is DecodeResult.Failure -> false
            }
        },
    )

    override fun validate(arguments: JsonElement): List<String> = when (val decoded = decodeOrError(arguments)) {
        is DecodeResult.Failure -> listOf(decoded.message)
        is DecodeResult.Success -> validateArgs(decoded.value)
    }

    override suspend fun execute(
        arguments: JsonElement,
        context: ToolExecutionContext,
    ): ToolOutcome {
        // 入参业务校验已由 AgentLoop 在调度前通过 validate 完成，这里只做解码后执行
        val args = when (val decoded = decodeOrError(arguments)) {
            is DecodeResult.Failure -> return ToolOutcome.error(decoded.message)
            is DecodeResult.Success -> decoded.value
        }
        return handler(args, context)
    }

    private fun decodeOrError(arguments: JsonElement): DecodeResult<Args> = try {
        DecodeResult.Success(json.decodeFromJsonElement(serializer, arguments))
    } catch (error: SerializationException) {
        DecodeResult.Failure(error.message ?: "Invalid tool arguments")
    } catch (error: IllegalArgumentException) {
        DecodeResult.Failure(error.message ?: "Invalid tool arguments")
    }

    private sealed interface DecodeResult<out T> {
        data class Success<T>(val value: T) : DecodeResult<T>
        data class Failure(val message: String) : DecodeResult<Nothing>
    }
}
