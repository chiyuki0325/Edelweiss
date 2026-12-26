package ink.chyk.edelweiss.agent.timeline

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 一次模型调用及其工具执行的结果。
 *
 * step 是模型调用边界，不是业务上的「一轮」。一个 step 内 assistant 的内容和它触发的
 * 所有工具结果是一个原子单位：要么整体可见，要么整体不可见。
 */
@Serializable
data class AgentStep(
    /** 数据库记录 ID；为空表示还没有落盘。 */
    val id: Long = 0,
    /** 时间线排序键，取开始这次 step 时快照预先占好的序号。 */
    override val seq: Long,
    val agentId: String,
    /** 取快照、开始调用模型的时刻；只用于审计。 */
    val stepStartedAt: Instant,
    /** 真正写完盘的时刻；只用于审计和恢复，不参与排序。 */
    val committedAt: Instant? = null,
    val status: StepStatus = StepStatus.PENDING,
    val entries: List<StepEntry> = emptyList(),
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val modelName: String = "",
    /** 随步骤保存的内部记录，不进入模型消息。 */
    val ext: JsonObject? = null,
) : TimelineEntry {

    /** assistant 和工具结果按 journal 里的原始顺序进入模型上下文。 */
    override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> {
        val messages = ArrayList<LlmMessage>(entries.size)
        for (entry in entries) {
            when (entry) {
                is StepEntry.Assistant -> {
                    if (entry.content.isNotEmpty()) {
                        messages += LlmMessage.Assistant(entry.content)
                    }
                }

                is StepEntry.ToolResult -> {
                    messages += LlmMessage.ToolResult(entry.callId, entry.content)
                }
            }
        }
        return messages
    }
}

enum class StepStatus {
    /** 已落盘、工具还没执行完；不参与上下文组装。 */
    PENDING,

    /** 完整可用的 step，参与上下文组装。 */
    COMPLETED,

    /** 被中断或恢复时放弃的 step，不参与上下文组装。 */
    ABORTED,
}

/**
 * step journal 里的一条记录。
 *
 * 内部顺序就是模型输出和工具结果的原始顺序。整个 step 共用 [AgentStep.seq] 作为排序键，
 * 所以工具调用和工具结果不会被中途到达的外部消息劈开。
 *
 * 子类型用 `@SerialName` 固定为短名称：entries 会作为 JSON 落盘，不能把类名或包名写进持久化格式，
 * 否则重命名/移动类后旧记录无法反序列化。
 */
@Serializable
sealed interface StepEntry {
    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val content: List<LlmOutputContent>,
    ) : StepEntry

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val callId: String,
        val content: List<LlmInputContent>,
        // 对应旧 Edelweiss 的 requiresFollowUp 设计
        // 在部分工具里，如果为 true，则继续 agent loop
        // 在另一部分工具里，无视，写死为 true，即直接 -> IDLE
        val stillWorking: Boolean,
    ) : StepEntry
}
