package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.prompt.PromptRenderer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class MediaConfiguration {
    @Bean
    fun frameExtractor(): FrameExtractor = FrameExtractor()

    @Bean
    fun imageDescriber(
        agentRegistry: AgentRegistry,
        mediaCache: MediaCache,
        promptRenderer: PromptRenderer,
    ): ImageDescriber = ImageDescriber(
        agentRegistry = agentRegistry,
        mediaCache = mediaCache,
        promptRenderer = promptRenderer,
    )

    @Bean
    fun animationDescriber(
        agentRegistry: AgentRegistry,
        mediaCache: MediaCache,
        promptRenderer: PromptRenderer,
        frameExtractor: FrameExtractor,
    ): AnimationDescriber = AnimationDescriber(
        agentRegistry = agentRegistry,
        mediaCache = mediaCache,
        promptRenderer = promptRenderer,
        frameExtractor = frameExtractor,
    )
}
