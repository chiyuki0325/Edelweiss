package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import kotlinx.coroutines.flow.SharedFlow

/** 账号／连接级资源，由应用统一启停，同一平台的 chat 共享一个实例。 */
interface PlatformClient {
    val events: SharedFlow<StoredChatEvent>
    val isRunning: Boolean

    fun start()
    fun stop()
}

/** 统一 chat ID 包含平台前缀；数值部分沿用平台的 Long ID，OneBot 私聊另带 private 标记。 */
internal fun chatPlatform(chatId: String): String {
    require(
        Regex("""telegram:-?[1-9]\d*|onebot:(private:)?[1-9]\d*""").matches(chatId) &&
            chatId.substringAfterLast(':').toLongOrNull() != null,
    ) { "Invalid chat ID: $chatId" }
    return chatId.substringBefore(':')
}
