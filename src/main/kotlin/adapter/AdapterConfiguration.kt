package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.MediaDescriptionRepository
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AdapterConfiguration {
    @Bean
    fun inboundMediaEnricher(
        config: AppConfig,
        mediaCache: MediaCache,
        mediaDescriptions: MediaDescriptionRepository,
        mediaDescriber: MediaDescriber,
    ): InboundMediaEnricher = InboundMediaEnricher(
        chats = config.chats,
        mediaCache = mediaCache,
        mediaDescriptions = mediaDescriptions,
        mediaDescriber = mediaDescriber,
    )

    @Bean
    fun adapterRegistry(
        config: AppConfig,
        clients: ObjectProvider<PlatformClient>,
    ): AdapterRegistry = AdapterRegistry(config.chats.keys, clients)
}
