package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.ToolExecutionLane
import ink.chyk.edelweiss.agent.ToolOutcome
import ink.chyk.edelweiss.agent.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.objectSchema
import ink.chyk.edelweiss.agent.typedTool
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val SLEEP_TOOL_NAME = "sleep"

private const val SLEEP_MIN_SECONDS = 1
private const val SLEEP_MAX_SECONDS = 300

@Serializable
private data class SleepArgs(
    val seconds: Double,
    val reason: String? = null,
)

/**
 * 暂停当前运行指定秒数再继续的工具。
 *
 * 入参先夹到 1–300 秒再取整，结果里回填实际睡眠的秒数。
 * 位于 [ToolExecutionLane.READONLY]，与其他只读工具并发；不转后台，等待期间模型不会继续往下走。
 */
object SleepTool : AgentTool by typedTool<SleepArgs>(
    name = SLEEP_TOOL_NAME,
    description =
        "Pause execution for a specified number of seconds before continuing. " +
            "Use this to wait for an external process to finish, avoid busy-polling, " +
            "or introduce a deliberate delay before the next action.",
    parameters = objectSchema {
        number(
            name = "seconds",
            description = "Seconds to sleep. Must be between $SLEEP_MIN_SECONDS and $SLEEP_MAX_SECONDS.",
            required = true,
        )
        string(
            name = "reason",
            description = "Brief note on why you are sleeping (not shown to anyone).",
        )
    },
    lane = ToolExecutionLane.READONLY,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    execute = { args ->
        val clamped = args.seconds
            .coerceIn(SLEEP_MIN_SECONDS.toDouble(), SLEEP_MAX_SECONDS.toDouble())
            .roundToInt()
        delay(clamped.seconds)
        ToolOutcome.json(
            buildJsonObject {
                put("ok", true)
                put("slept_seconds", clamped)
            },
            stillWorking = true,
        )
    },
)
