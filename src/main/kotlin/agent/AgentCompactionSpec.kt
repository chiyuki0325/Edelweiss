package ink.chyk.edelweiss.agent

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 单个 agent 的上下文压缩配置。
 *
 * [maxContextTokens] 控制什么时候触发压缩，[workingWindowTokens] 控制压完后最近的内容留多少不压。
 * 注意两者的计算范围不同：触发压缩时看的是整次请求发给模型的总输入（包含 system、上一轮摘要和本步刚产生的内容），
 * 而保留近期内容时只算各条时间线条目本身。
 */
data class AgentCompactionSpec(
    /** 触发压缩的 token 阈值，按整次请求的输入大小算。 */
    val maxContextTokens: Long,
    /** 压缩后保留在末尾、不写进摘要的近期条目 token 预算。 */
    val workingWindowTokens: Long,
    /**
     * 负责写摘要的模型。
     *
     * 为 null 时直接用主模型（[AgentSpec.model]），同时原样带上主对话的 tools 和 system prompt，
     * 尽量复用上一步的 KV 缓存；单独指定模型时则改用压缩专用的 system prompt，也不带 tools。
     */
    val model: String? = null,
    /**
     * 附在待压缩记录后面的提示词，用来告诉模型怎么写摘要。
     *
     * 默认要一份「交接摘要」：让下一个接手这份上下文的模型知道进度、约束和下一步该做什么。
     * 聊天会覆盖成自己的群聊摘要模板，因为它对消息格式和引用有额外要求。
     */
    val instructionPrompt: suspend () -> String = { HANDOFF_INSTRUCTION_PROMPT },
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
        require(model == null || model.isNotBlank()) { "compaction model must not be blank" }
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

/** 一份上下文落在哪一档。 */
sealed interface CompactionDecision {
    /** 还很宽裕，不必动它。 */
    data object WithinBudget : CompactionDecision

    /** 到了压缩水位，可以压一次腾空间。 */
    data object Compact : CompactionDecision

    /** 已经超过模型窗口，而这个 agent 没有压缩策略，历史该丢掉了。 */
    data class Overflow(val estimatedTokens: Long, val contextWindowTokens: Long) : CompactionDecision
}

/**
 * 判断上下文占用落在哪一档。
 *
 * [compactAt] 是触发压缩的水位，为 null 表示这个 agent 没有压缩策略。两类 agent 走的是互斥的两条判断：
 *
 * - 有压缩策略的，超过 [compactAt] 就去压，永远不会用满。压不下来也只能带着超限的上下文发请求，
 *   由提供商自己拒绝。
 * - 没有压缩策略的，历史本来就没有保留价值，超过 [window] 就用满、该丢掉了。
 */
fun decideContextBudget(estimatedTokens: Long, compactAt: Long?, window: Long?): CompactionDecision = when {
    compactAt != null ->
        if (estimatedTokens > compactAt) CompactionDecision.Compact else CompactionDecision.WithinBudget

    window != null && estimatedTokens > window ->
        CompactionDecision.Overflow(estimatedTokens, window)

    else -> CompactionDecision.WithinBudget
}
