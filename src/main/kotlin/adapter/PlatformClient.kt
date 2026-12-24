package ink.chyk.edelweiss.adapter

/** 账号／连接级资源，由应用统一启停，同一平台的 chat 共享一个实例。 */
interface PlatformClient {
    val platform: String
    val connectedAtMs: Long?
    val isConnected: Boolean get() = connectedAtMs != null
    val isRunning: Boolean

    fun start()
    fun stop()
}

/** 统一 chat ID 包含平台前缀；数值部分沿用平台的 Long ID，OneBot 私聊另带 private 标记，QQ Bot 带 c2c/group 场景标记。 */
internal fun chatPlatform(chatId: String): String {
    require(
        Regex(
            """telegram:-?[1-9]\d*|onebot:(?:private:)?[1-9]\d*|qqbot:(?:c2c|group):[A-Za-z0-9_.=-]+""",
        ).matches(chatId),
    ) { "Invalid chat ID: $chatId" }
    return chatId.substringBefore(':')
}
