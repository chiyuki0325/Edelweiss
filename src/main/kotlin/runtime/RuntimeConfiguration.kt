package ink.chyk.edelweiss.runtime

import ink.chyk.edelweiss.config.AppConfig
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class RuntimeConfiguration {
    @Bean
    fun workspaceRuntime(config: AppConfig): WorkspaceRuntime =
        WorkspaceRuntime(config.runtime)
}
