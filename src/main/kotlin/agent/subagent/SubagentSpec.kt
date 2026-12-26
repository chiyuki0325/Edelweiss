package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import kotlin.time.Duration

/**
 * 子代理能力的配方，由持有者声明。
 *
 * 管理器创建时记下持有者配方的 [AgentSpec.model]、[AgentSpec.backgroundThreshold] 和 [AgentSpec.outputLimiter]；
 * 这里的 [model] / [backgroundThreshold] 为 null 时沿用记下的值，输出限制器始终沿用持有者的。
 */
data class SubagentSpec(
    /** 子代理用的模型；null 时用持有者配方的 model。 */
    val model: String? = null,
    /** 子代理的系统提示词。 */
    val systemPrompt: (Agent) -> String,
    val renderWorkMetadata: WorkMetadataRenderer = { "" },
    /** 子代理的工具，不含通信工具。 */
    val tools: (Agent) -> List<AgentTool>,
    val maxSteps: Int = 32,
    /** 这棵子树最多有几层子代理；1 表示只有直接子代理。 */
    val maxDepth: Int = 1,
    /** 子代理的上下文压缩策略，必填。 */
    val compaction: AgentCompactionSpec,
    /** 允许转后台的工具的前台等待阈值；null 时用持有者的。 */
    val backgroundThreshold: Duration? = null,
    val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,
    val maxConcurrentToolCalls: Int = AgentSpec.DEFAULT_MAX_CONCURRENT_TOOL_CALLS,
) {
    init {
        require(model == null || model.isNotBlank()) { "model must not be blank" }
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(maxDepth > 0) { "maxDepth must be positive" }
        require(backgroundThreshold == null || backgroundThreshold.isPositive()) {
            "backgroundThreshold must be positive"
        }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
        require(maxConcurrentToolCalls > 0) { "maxConcurrentToolCalls must be positive" }
    }
}
