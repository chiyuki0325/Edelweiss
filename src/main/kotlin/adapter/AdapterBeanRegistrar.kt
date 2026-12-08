package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.onebot.OneBotAdapter
import ink.chyk.edelweiss.adapter.onebot.OneBotClient
import ink.chyk.edelweiss.adapter.onebot.OneBotGroupAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.adapter.telegram.TelegramGroupAdapter
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import ink.chyk.edelweiss.session.ChatSession
import org.springframework.beans.factory.BeanRegistrar
import org.springframework.beans.factory.BeanRegistry
import org.springframework.core.env.Environment

/**
 * 将配置中的每个chat的Adapter注册为独立的Bean，供消费者通过Spring注入。
 * 同平台的chat共享一个Client及其连接、联系人缓存。
 * Adapter的Bean名称保留完整chat ID，例如adapter:telegram:-100123，可用于@Qualifier定向注入。
 * 配置由AppBeanRegistrar在注册阶段加载，supplier中的依赖则在Spring实例化Bean时取得。
 *
 * TODO: TelegramClient/OneBotClient 依赖 SmartLifecycle 仍作为独立 Bean；
 * 后续整理 ChatSession 时，考虑把按 chatId 查找的 Adapter/ChatSession 收成 Registry 形状。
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
                    for (chatId in chats) {
                        if (chatId.startsWith("onebot:private:")) {
                            registry.registerBean("adapter:$chatId", OneBotAdapter::class.java) { spec ->
                                spec.supplier { OneBotAdapter(chatId, it.bean(OneBotClient::class.java)) }
                            }
                        } else {
                            registry.registerBean("adapter:$chatId", OneBotGroupAdapter::class.java) { spec ->
                                spec.supplier { OneBotGroupAdapter(chatId, it.bean(OneBotClient::class.java)) }
                            }
                        }
                    }
                }
                else -> error("Unknown platform: $platform")
            }
        }
        for ((chatId, chatConfig) in config.chats) {
            registry.registerBean("chatSession:$chatId", ChatSession::class.java) { spec ->
                spec.supplier { context ->
                    ChatSession(
                        adapter = context.bean("adapter:$chatId", Adapter::class.java),
                        repository = context.bean(ChatEventRepository::class.java),
                        compactions = context.bean(AgentCompactionRepository::class.java),
                        projectionEnabled = chatConfig.projectionEnabled,
                    )
                }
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
