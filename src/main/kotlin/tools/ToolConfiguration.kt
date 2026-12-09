package ink.chyk.edelweiss.tools

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class ToolConfiguration {
    @Bean
    fun chatToolFactory(): ChatToolFactory = ChatToolFactory()
}
