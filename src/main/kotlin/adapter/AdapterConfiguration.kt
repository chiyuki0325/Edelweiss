package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.session.ChatSession
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AdapterConfiguration {
    @Bean
    fun chatEventDispatcher(
        config: AppConfig,
        clients: ObjectProvider<PlatformClient>,
        sessions: ObjectProvider<ChatSession>,
    ): ChatEventDispatcher = ChatEventDispatcher(config.chats, clients, sessions)
}
