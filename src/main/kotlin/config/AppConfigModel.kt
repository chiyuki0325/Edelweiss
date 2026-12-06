package ink.chyk.edelweiss.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

// 配置建模

data class AppConfig(
    val models: Map<String, ModelConfig> = emptyMap(),
    val database: DatabaseConfig = DatabaseConfig(),
    val mediaCache: MediaCacheConfig = MediaCacheConfig(),
    val telegram: TelegramConfig? = null,
    val onebot: OneBotConfig? = null,
    // key为统一chat ID，如telegram:-100123、onebot:123、onebot:private:456；同时决定要启动哪些平台。
    val chats: Map<String, ChatConfig> = emptyMap(),
)

/** 单个chat的消费配置，接入目标由AppConfig.chats的key指定。 */
data class ChatConfig(
    /** 使用的模型配置项名，对应AppConfig.models的key。 */
    val model: String = "primary",
    // 按事件条数限制待消费队列；队列满时记录错误并跳过本次消费，事件已保存在数据库中。
    val eventQueueCapacity: Int = 256,
    val projectionEnabled: Boolean = true,
) {
    init {
        require(eventQueueCapacity > 0) { "chat.eventQueueCapacity必须为正数" }
    }
}

data class OneBotConfig(
    val accessToken: String,
    val host: String = "127.0.0.1",
    val port: Int = 13001,
    val requestTimeoutSec: Long = 30,
) {
    init {
        require(accessToken.isNotBlank()) { "onebot.accessToken不能为空" }
        require(port in 1..65535) { "onebot.port必须为有效端口" }
        require(requestTimeoutSec > 0) { "onebot.requestTimeoutSec必须为正数" }
    }

    override fun toString(): String =
        "OneBotConfig(accessToken=***, host=$host, port=$port, requestTimeoutSec=$requestTimeoutSec)"
}

data class TelegramConfig(
    val wsUrl: String,
    val key: String,
    val requestTimeoutSec: Long = 60,
) {
    init {
        require(wsUrl.startsWith("ws://") || wsUrl.startsWith("wss://")) { "telegram.wsUrl必须是WS地址" }
        require(key.isNotBlank()) { "telegram.key不能为空" }
        require(requestTimeoutSec > 0) { "telegram.requestTimeoutSec必须为正数" }
    }

    override fun toString(): String = "TelegramConfig(key=***, requestTimeoutSec=$requestTimeoutSec)"
}

data class ModelConfig(
    val apiBaseUrl: String,
    val apiKey: String,
    val model: String,
    val apiFormat: ModelApiFormat = ModelApiFormat.CHAT_COMPLETIONS,
    val maxImagesAllowed: Int? = null,
    val timeoutSec: Long? = null,
    val maxConcurrency: Int? = null,
    val extraBody: JsonObject? = null,
    val localForceMaxRetries: Int = 3,
    val toolChoice: ToolChoice? = null,
) {
    init {
        require(maxConcurrency == null || maxConcurrency > 0) {
            "maxConcurrency 必须为正整数"
        }
        require(localForceMaxRetries >= 0) {
            "localForceMaxRetries 必须为非负整数"
        }
    }

    override fun toString(): String =
        "ModelConfig(" +
                "apiBaseUrl=$apiBaseUrl, " +
                "apiKey=***, " +
                "model=$model, " +
                "apiFormat=$apiFormat, " +
                "maxImagesAllowed=$maxImagesAllowed, " +
                "timeoutSec=$timeoutSec, " +
                "maxConcurrency=$maxConcurrency, " +
                "extraBodyKeys=${extraBody?.keys}, " +
                "localForceMaxRetries=$localForceMaxRetries, " +
                "toolChoice=$toolChoice" +
                ")"
}

@Serializable
enum class ModelApiFormat {
    CHAT_COMPLETIONS,
    RESPONSES,
    ANTHROPIC_MESSAGES,
}

enum class ToolChoice {
    FORCE,
    LOCAL_FORCE,
    NONE,
    LOCAL_NONE,
}

data class DatabaseConfig(
    val path: String = "./data/edelweiss.db",
)

/**
 * 全局媒体缓存配置。
 *
 * 缓存以媒体内容 hash 为键，跨 chat 共享，所以放在全局而不是单个 chat 下面。
 * [ttlDays] 按最近访问时间计算；超过这个天数没有再次被读取的条目会被清理。
 */
data class MediaCacheConfig(
    val ttlDays: Int = 30,
) {
    init {
        require(ttlDays > 0) { "mediaCache.ttlDays必须为正数" }
    }

    val ttl: Duration get() = ttlDays.days
}
