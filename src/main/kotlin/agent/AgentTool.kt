package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmTool
import kotlinx.serialization.json.JsonElement

/**
 * 创建 AgentLoop 时装配给它的工具。
 *
 * TODO: 暂未详细设计。
 *
 * 工具不是 AgentLoop 的固定能力，而是创建时的参数：聊天代理组装 send_message 等工具，
 * 多轮读图的代理一个工具都不装，只跑模型循环。[definition] 发给模型，[execute] 执行模型返回的调用。
 *
 * TODO(PENDING 恢复): 恢复 PENDING step 时需要知道工具能否安全重跑。等恢复逻辑落地后，
 * 这里再加恢复策略字段；在此之前 PENDING 只保留在 journal 里，不参与上下文组装。
 */
interface AgentTool {
    val definition: LlmTool

    suspend fun execute(arguments: JsonElement): ToolOutcome
}

/**
 * 一次工具执行的返回值。
 *
 * [stillWorking] 对应旧 Edelweiss 工具返回里的 still_working：为 true 表示模型还需要继续
 * 调用模型/工具，AgentLoop 不应在当前 step 后停下。
 */
data class ToolOutcome(
    val content: List<LlmInputContent>,
    val stillWorking: Boolean = false,
)
