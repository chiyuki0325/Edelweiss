package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.MediaCacheRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 全局媒体缓存的 Spring 装配。
 *
 * [MediaCache] 是无状态服务，容器里只有一个实例；需要按 [MediaId] 存取媒体的地方直接注入它。
 * TTL 来自全局 `mediaCache` 配置。
 */
@Configuration(proxyBeanMethods = false)
class MediaCacheConfiguration {
    @Bean
    fun mediaCache(
        config: AppConfig,
        repository: MediaCacheRepository,
    ): MediaCache = MediaCache(repository, config.mediaCache.ttl)
}
