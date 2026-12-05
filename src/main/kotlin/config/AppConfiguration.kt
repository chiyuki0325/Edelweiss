package ink.chyk.edelweiss.config

import ink.chyk.edelweiss.adapter.AdapterBeanRegistrar
import ink.chyk.edelweiss.llm.LlmBeanRegistrar
import org.springframework.beans.factory.BeanRegistrar
import org.springframework.beans.factory.BeanRegistry
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@Import(AppBeanRegistrar::class)
class AppConfiguration

class AppBeanRegistrar : BeanRegistrar {
    override fun register(registry: BeanRegistry, env: Environment) {
        val config = AppConfigLoader.load()
        registry.registerBean("appConfig", AppConfig::class.java) { spec ->
            spec.supplier { config }
        }
        registry.register(LlmBeanRegistrar(config))
        registry.register(AdapterBeanRegistrar(config))
    }
}
