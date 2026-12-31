package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.config.ToolChoice
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 单个 agent 的上下文压缩配置。
 *
 * [maxContextTokens] 控制什么时候触发压缩，[workingWindowTokens] 控制压完后最近的内容留多少不压。
 * 注意两者的计算范围不同：触发压缩时看的是整次请求发给模型的总输入（包含 system、上一轮摘要和本步刚产生的内容），
 * 而保留近期内容时只算Session 条目本身。
 */
data class AgentCompactionSpec(
    /** 触发压缩的 token 阈值，按整次请求的输入大小算。 */
    val maxContextTokens: Long,
    /** 压缩后保留在末尾、不写进摘要的近期条目 token 预算。 */
    val workingWindowTokens: Long,
    /**
     * 附在待压缩记录后面的提示词，用来告诉模型怎么写摘要。
     *
     * 默认要一份「交接摘要」：让下一个接手这份上下文的模型知道进度、约束和下一步该做什么。
     * 聊天会覆盖成自己的群聊摘要模板，因为它对消息格式和引用有额外要求。
     */
    val instructionPrompt: suspend (Agent) -> String = { HANDOFF_INSTRUCTION_PROMPT },
    /**
     * 主模型配了 [ToolChoice.FORCE] 时，借哪个工具的哪个字符串参数承载纯文本摘要。
     *
     * FORCE 下提供商不允许纯文本，摘要只能放进一次工具调用的参数里；工具列表又必须和刚才的 step 完全一致
     * ，所以只能借用调用方工具列表里已有的工具。FORCE 下组装时校验工具和参数，其他模式忽略此项。
     */
    val forcedSummaryTool: ForcedSummaryTool? = null,
    /** 从上次替代前缀和本次覆盖的记录中提取放在摘要前的应用信息。 */
    val summaryPrefix: (List<Item>) -> List<Item> = { emptyList() },
    /** 压缩失败时的最大尝试次数（含首次）；用完后本轮 run 不再重试。 */
    val maxAttempts: Int = 3,
    /** 两次重试之间的等待时间。 */
    val retryDelay: Duration = 10.seconds,
) {
    init {
        require(maxContextTokens > 0) { "maxContextTokens must be positive" }
        require(workingWindowTokens >= 0) { "workingWindowTokens must not be negative" }
        require(workingWindowTokens < maxContextTokens) {
            "workingWindowTokens must be less than maxContextTokens"
        }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(!retryDelay.isNegative()) { "retryDelay must not be negative" }
    }

    companion object {
        /** 照抄 Codex 的上下文检查点提示词，要求写一份能让下一个模型接着干的交接摘要。 */
        val HANDOFF_INSTRUCTION_PROMPT: String = """
            You are performing a CONTEXT CHECKPOINT COMPACTION. Create a handoff summary for another LLM that will resume the task.

            Include:
            - Current progress and key decisions made
            - Important context, constraints, or user preferences
            - What remains to be done (clear next steps)
            - Any critical data, examples, or references needed to continue

            Be concise, structured, and focused on helping the next LLM seamlessly continue the work.
        """.trimIndent()
    }
}

/** 借来承载纯文本摘要的工具，见 [AgentCompactionSpec.forcedSummaryTool]。 */
data class ForcedSummaryTool(
    /** 工具名，必须在工具列表里存在。 */
    val name: String,
    /** 接收摘要的字符串参数名，必须在该工具的参数 schema 里声明。 */
    val argument: String,
)
