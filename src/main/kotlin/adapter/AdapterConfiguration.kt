package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.media.AnimationDescriber
import ink.chyk.edelweiss.media.ImageDescriber
import ink.chyk.edelweiss.media.MediaCache
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AdapterConfiguration {
    @Bean
    fun inboundMediaEnricher(
        config: AppConfig,
        mediaCache: MediaCache,
        imageDescriber: ImageDescriber,
        animationDescriber: AnimationDescriber,
    ): InboundMediaEnricher = InboundMediaEnricher(
        chats = config.chats,
        mediaCache = mediaCache,
        imageDescriber = imageDescriber,
        animationDescriber = animationDescriber,
    )

    @Bean
    fun adapterRegistry(
        config: AppConfig,
        clients: ObjectProvider<PlatformClient>,
    ): AdapterRegistry = AdapterRegistry(config.chats.keys, clients)
}
