package ink.chyk.edelweiss.prompt

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class PromptConfiguration {
    @Bean
    fun promptRenderer(): PromptRenderer = PromptRenderer()
}
