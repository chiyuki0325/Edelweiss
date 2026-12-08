package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.onebot.OneBotClient
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import org.springframework.beans.factory.BeanRegistrar
import org.springframework.beans.factory.BeanRegistry
import org.springframework.core.env.Environment

/**
 * 按配置中启用的平台注册对应的 [PlatformClient] Bean，由 Spring SmartLifecycle 统一启停。
 *
 * 同平台的多个 chat 共享一个 Client 及其连接、联系人缓存；各 chat 的 [Adapter] 由 [AdapterRegistry] 管理。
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
                                settings,
                                chats.toSet(),
                                context.bean(ChatEventRepository::class.java),
                                context.bean(InboundMediaEnricher::class.java),
                            )
                        }
                    }
                }

                "onebot" -> {
                    val settings = requireNotNull(config.onebot) { "OneBot chats require onebot configuration" }
                    registry.registerBean("oneBotClient", OneBotClient::class.java) { spec ->
                        spec.supplier { context ->
                            OneBotClient(
                                settings,
                                chats.toSet(),
                                context.bean(OneBotInboxRepository::class.java),
                                context.bean(InboundMediaEnricher::class.java),
                            )
                        }
                    }
                }

                else -> error("Unknown platform: $platform")
            }
        }
    }
}

/** 统一chat ID包含平台前缀；数值部分沿用平台的Long ID，OneBot私聊另带private标记。 */
internal fun chatPlatform(chatId: String): String {
    require(
        Regex("""telegram:-?[1-9]\d*|onebot:(private:)?[1-9]\d*""").matches(chatId) &&
            chatId.substringAfterLast(':').toLongOrNull() != null,
    ) { "Invalid chat ID: $chatId" }
    return chatId.substringBefore(':')
}
