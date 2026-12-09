package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.chat.ChatToolProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class ToolConfiguration {
    @Bean
    fun chatToolProvider(): ChatToolProvider = ChatToolFactory()
}
