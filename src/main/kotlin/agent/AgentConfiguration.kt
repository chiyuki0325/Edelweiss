package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.llm.LlmRegistry
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * agent 相关的 Spring 装配。
 *
 * Spring 只管理一个单例 [AgentRegistry]，不把单个 [Agent] 注册成 Bean；
 * 聊天调度器由 `chat` 包跟着具体会话创建，不注册为全局单例。
 */
@Configuration(proxyBeanMethods = false)
class AgentConfiguration {
    @Bean(destroyMethod = "close")
    fun agentRegistry(
        llmRegistry: LlmRegistry,
        stepRepository: AgentStepRepository,
        compactionRepository: AgentCompactionRepository,
        workspaceRuntime: ObjectProvider<WorkspaceRuntime>,
    ): AgentRegistry = AgentRegistry(
        llmRegistry = llmRegistry,
        stepRepository = stepRepository,
        compactionRepository = compactionRepository,
        outputLimiter = ToolOutputLimiter(runtime = workspaceRuntime.ifAvailable),
    )

    @Bean
    fun contextCompactor(
        agentRegistry: AgentRegistry,
        chatEventRepository: ChatEventRepository,
        stepRepository: AgentStepRepository,
        compactionRepository: AgentCompactionRepository,
        promptRenderer: PromptRenderer,
    ): ContextCompactor = ContextCompactor(
        agentRegistry = agentRegistry,
        chatEventRepository = chatEventRepository,
        stepRepository = stepRepository,
        compactionRepository = compactionRepository,
        promptRenderer = promptRenderer,
    )
}
