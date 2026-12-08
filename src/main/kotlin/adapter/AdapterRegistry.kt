package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.onebot.OneBotAdapter
import ink.chyk.edelweiss.adapter.onebot.OneBotClient
import ink.chyk.edelweiss.adapter.onebot.OneBotGroupAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.adapter.telegram.TelegramGroupAdapter
import org.springframework.beans.factory.ObjectProvider

/**
 * 按 chatId 查找聊天 [Adapter] 的单例注册表。
 *
 * 平台客户端通过 [ObjectProvider] 惰性解析，避免 Spring 因直接 Bean 依赖把
 * `PlatformClient(phase=100)` 提前到 `ChatSessionRegistry(phase=0)` 之前启动。
 */
class AdapterRegistry private constructor(
    private val provider: () -> Map<String, Adapter>,
) {
    constructor(adapters: Map<String, Adapter>) : this({ adapters.toMap() })

    constructor(
        chatIds: Set<String>,
        clients: ObjectProvider<PlatformClient>,
    ) : this({ buildAdapters(chatIds, clients.orderedStream().toList()) })

    private val adapters: Map<String, Adapter> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { provider() }

    val all: Collection<Adapter> get() = adapters.values

    fun find(chatId: String): Adapter? = adapters[chatId]

    fun resolve(chatId: String): Adapter =
        requireNotNull(adapters[chatId]) { "Unknown adapter for chat '$chatId'" }

    companion object {
        private fun buildAdapters(
            chatIds: Set<String>,
            clients: List<PlatformClient>,
        ): Map<String, Adapter> {
            val telegramClient = clients.filterIsInstance<TelegramClient>().singleOrNull()
            val oneBotClient = clients.filterIsInstance<OneBotClient>().singleOrNull()
            return buildMap(chatIds.size) {
                for (chatId in chatIds) {
                    val adapter: Adapter = when (val platform = chatPlatform(chatId)) {
                        "telegram" -> {
                            val client = requireNotNull(telegramClient) {
                                "Telegram chat '$chatId' requires a registered TelegramClient"
                            }
                            if (chatId.startsWith("telegram:-")) {
                                TelegramGroupAdapter(chatId, client)
                            } else {
                                TelegramAdapter(chatId, client)
                            }
                        }

                        "onebot" -> {
                            val client = requireNotNull(oneBotClient) {
                                "OneBot chat '$chatId' requires a registered OneBotClient"
                            }
                            if (chatId.startsWith("onebot:private:")) {
                                OneBotAdapter(chatId, client)
                            } else {
                                OneBotGroupAdapter(chatId, client)
                            }
                        }

                        else -> error("Unknown platform: $platform")
                    }
                    put(chatId, adapter)
                }
            }
        }
    }
}
