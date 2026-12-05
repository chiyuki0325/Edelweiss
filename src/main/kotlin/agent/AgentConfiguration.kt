package ink.chyk.edelweiss.agent

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 代理相关的 Spring 装配。
 *
 * AgentScheduler 每个 AgentLoop 一个，跟着 loop 一起创建，不在这里注册成单例 Bean；
 * Spring 只负责长期持有 [AgentLoop]。
 */
@Configuration(proxyBeanMethods = false)
class AgentConfiguration {
    @Bean
    fun agentRegistry(): AgentRegistry = AgentRegistry()
}
