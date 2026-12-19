package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.adapter.PlatformApiAdapter
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

const val PLATFORM_API_TOOL_NAME = "call_platform_api"

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.chat.tools.PlatformApiTool")

@Serializable
private data class PlatformApiArgs(
    val method: String,
    val params: JsonObject? = null,
)

/**
 * 让主聊天 agent 直接调用当前聊天平台的原生 API。
 *
 * 工具自身不判断平台：方法名规则、当前聊天目标补全、凭证过滤和错误脱敏都由
 * [PlatformApiAdapter] 的平台实现负责。成功结果直接返回平台 JSON，不再包装调用元数据。
 */
fun platformApiTool(adapter: PlatformApiAdapter): AgentTool {
    val spec = adapter.platformApiSpec
    return typedTool<PlatformApiArgs>(
        name = PLATFORM_API_TOOL_NAME,
        description = spec.description,
        parameters = objectSchema {
            string(
                name = "method",
                description = spec.methodDescription,
                required = true,
            )
            obj(
                name = "params",
                description = spec.paramsDescription,
                additionalProperties = true,
            )
        },
        lane = ToolExecutionLane.SERIAL,
        recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
        validate = { args ->
            if (args.method.isBlank()) listOf("method must not be blank") else emptyList()
        },
    ) { args ->
        val startedAtMs = System.currentTimeMillis()
        try {
            val result = adapter.callPlatformApi(args.method, args.params ?: JsonObject(emptyMap()))
            logger.info(
                "call_platform_api called: chatId={} method={} durationMs={}",
                adapter.chatId,
                args.method,
                System.currentTimeMillis() - startedAtMs,
            )
            ToolOutcome.json(result)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn(
                "call_platform_api failed: chatId={} method={} durationMs={}",
                adapter.chatId,
                args.method,
                System.currentTimeMillis() - startedAtMs,
                error,
            )
            ToolOutcome.error(error.message ?: "Platform API call failed")
        }
    }
}
