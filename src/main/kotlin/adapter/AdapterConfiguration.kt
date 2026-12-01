package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.config.AppConfig
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AdapterConfiguration {
    @Bean
    fun chatEventDispatcher(
        config: AppConfig,
        clients: ObjectProvider<PlatformClient>,
        handlers: ObjectProvider<ChatEventHandler>,
    ): ChatEventDispatcher = ChatEventDispatcher(config.chats, clients, handlers)
}
