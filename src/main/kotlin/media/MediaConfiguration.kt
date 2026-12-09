package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.database.repos.MediaDescriptionRepository
import ink.chyk.edelweiss.prompt.PromptRenderer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class MediaConfiguration {
    @Bean
    fun frameExtractor(): FrameExtractor = FrameExtractor()

    @Bean
    fun mediaDescriber(
        agentRegistry: AgentRegistry,
        promptRenderer: PromptRenderer,
        descriptions: MediaDescriptionRepository,
        frameExtractor: FrameExtractor,
    ): MediaDescriber = MediaDescriber(
        agentRegistry = agentRegistry,
        promptRenderer = promptRenderer,
        descriptions = descriptions,
        frameExtractor = frameExtractor,
    )
}
