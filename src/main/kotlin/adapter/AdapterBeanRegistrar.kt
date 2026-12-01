package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.telegram.TelegramAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.adapter.telegram.TelegramGroupAdapter
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import org.springframework.beans.factory.BeanRegistrar
import org.springframework.beans.factory.BeanRegistry
import org.springframework.core.env.Environment

/**
 * 将配置中的每个chat的Adapter注册为独立的Bean，供消费者通过Spring注入。
 * 同平台的chat共享一个Client及其连接、联系人缓存。
 * Adapter的Bean名称保留完整chat ID，例如adapter:telegram:-100123，可用于@Qualifier定向注入。
 * 配置由AppBeanRegistrar在注册阶段加载，supplier中的依赖则在Spring实例化Bean时取得。
 */
class AdapterBeanRegistrar(private val config: AppConfig) : BeanRegistrar {
    override fun register(registry: BeanRegistry, env: Environment) {
        for ((platform, chats) in config.chats.keys.groupBy(::chatPlatform)) {
            when (platform) {
                "telegram" -> {
                    val settings = requireNotNull(config.telegram) { "Telegram chats require telegram configuration" }
                    registry.registerBean("telegramClient", TelegramClient::class.java) { spec ->
                        spec.supplier { context ->
                            TelegramClient(
                                settings, chats.toSet(), context.bean(ChatEventRepository::class.java),
                            )
                        }
                    }
                    // 以具体类型注册，Spring在实例化前也能识别HistoryAdapter等可选能力。
                    for (chatId in chats) {
                        if (chatId.startsWith("telegram:-")) {
                            registry.registerBean("adapter:$chatId", TelegramGroupAdapter::class.java) { spec ->
                                spec.supplier { TelegramGroupAdapter(chatId, it.bean(TelegramClient::class.java)) }
                            }
                        } else {
                            registry.registerBean("adapter:$chatId", TelegramAdapter::class.java) { spec ->
                                spec.supplier { TelegramAdapter(chatId, it.bean(TelegramClient::class.java)) }
                            }
                        }
                    }
                }
                else -> error("Unknown platform: $platform")
            }
        }
        // 假消费者也按chat注册并注入对应Adapter，后续agent层可沿用相同的依赖装配方式。
        for (chatId in config.chats.keys) {
            registry.registerBean("chatEventHandler:$chatId", LoggingChatEventHandler::class.java) { spec ->
                spec.supplier { LoggingChatEventHandler(it.bean("adapter:$chatId", Adapter::class.java)) }
            }
        }
    }
}

/** 统一chat ID包含平台前缀；数值部分沿用平台的Long ID。 */
internal fun chatPlatform(chatId: String): String {
    require(
        Regex("""telegram:-?[1-9]\d*""").matches(chatId) &&
            chatId.substringAfterLast(':').toLongOrNull() != null,
    ) { "Invalid chat ID: $chatId" }
    return chatId.substringBefore(':')
}
