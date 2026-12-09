package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.AdapterRegistry
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.ContextCompactor
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.tools.ChatToolFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class ChatConfiguration {
    @Bean
    fun chatSessionRegistry(
        config: AppConfig,
        clients: ObjectProvider<PlatformClient>,
        adapterRegistry: AdapterRegistry,
        eventRepository: ChatEventRepository,
        compactionRepository: AgentCompactionRepository,
        agentRegistry: AgentRegistry,
        contextCompactor: ContextCompactor,
        toolFactory: ObjectProvider<ChatToolFactory>,
    ): ChatSessionRegistry = ChatSessionRegistry(
        chats = config.chats,
        clients = clients,
        adapterRegistry = adapterRegistry,
        eventRepository = eventRepository,
        compactionRepository = compactionRepository,
        agentRegistry = agentRegistry,
        contextCompactor = contextCompactor,
        createTools = toolFactory.ifAvailable?.let { factory -> factory::createTools } ?: { emptyList() },
    )
}
