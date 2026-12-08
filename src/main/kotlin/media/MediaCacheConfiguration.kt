package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.MediaCacheRepository
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 全局媒体缓存的 Spring 装配。
 *
 * [MediaCache] 是无状态服务，容器里只有一个实例；需要按 [MediaId] 存取媒体的地方直接注入它。
 * TTL 来自全局 `mediaCache` 配置；容器启动时顺带执行一次过期清理。
 */
@Configuration(proxyBeanMethods = false)
class MediaCacheConfiguration {
    @Bean
    fun mediaCache(
        config: AppConfig,
        repository: MediaCacheRepository,
    ): MediaCache = MediaCache(repository, config.mediaCache.ttl)

    @Bean
    fun mediaCacheCleanupLifecycle(
        mediaCache: MediaCache,
    ): SmartLifecycle = MediaCacheCleanupLifecycle(mediaCache)
}

/**
 * 应用启动时按 TTL 清理过期媒体缓存。
 *
 * （phase 早于 ChatSessionRegistry(0) 与平台客户端，确保接收入站消息前先清理历史过期字节。）
 *
 * TODO: 未来可以改成后台定时清理，如果有连续跑几个月的需求
 */
private class MediaCacheCleanupLifecycle(
    private val mediaCache: MediaCache,
) : SmartLifecycle {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var running = false

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = -100

    @Synchronized
    override fun start() {
        if (running) return
        val removed = runBlocking { mediaCache.cleanup() }
        if (removed > 0) {
            logger.info("MediaCache startup cleanup removed {} expired entries", removed)
        } else {
            logger.debug("MediaCache startup cleanup found no expired entries")
        }
        running = true
    }

    @Synchronized
    override fun stop() {
        running = false
    }
}
