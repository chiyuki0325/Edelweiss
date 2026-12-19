package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.config.ToolChoice

/** [AgentSpec.localToolChoice] 的取值，决定一个 agent 是否拦截本地工具选择。 */
sealed interface LocalToolChoicePolicy {
    /** 跟随 [ink.chyk.edelweiss.config.ModelConfig.toolChoice]，只对 `LOCAL_FORCE` / `LOCAL_NONE` 生效。 */
    data object Inherit : LocalToolChoicePolicy

    /** 不挂载本地拦截。 */
    data object Disabled : LocalToolChoicePolicy

    /** 覆盖本次 agent 的本地策略。 */
    data class Override(val toolChoice: ToolChoice) : LocalToolChoicePolicy {
        init {
            require(toolChoice == ToolChoice.LOCAL_FORCE || toolChoice == ToolChoice.LOCAL_NONE) {
                "Override only accepts LOCAL_FORCE or LOCAL_NONE, got $toolChoice"
            }
        }
    }
}
