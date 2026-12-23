package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.chat.persistence.ChatEventRepository

/** QQ 官方 Bot 用原消息的时间线序号缩短模型看到的 ID，缺少原消息时仍可使用平台 ID。 */
class MessageIdMapper(val chatId: String) {
    val usesSequence = chatId.startsWith("qqbot:")

    fun modelVisibleId(messageId: String, originalSeq: Long? = null): String = when {
        !usesSequence -> messageId
        originalSeq != null -> "m$originalSeq"
        shortId.matches(messageId) || messageId.startsWith("~") -> "~$messageId"
        else -> messageId
    }

    suspend fun platformId(id: String, events: ChatEventRepository): String? {
        if (!usesSequence) return id
        if (!shortId.matches(id)) return id.removePrefix("~")
        val seq = id.substring(1).toLongOrNull() ?: return null
        return events.findMessageId(chatId, seq)
    }

    private companion object {
        val shortId = Regex("m[0-9]+")
    }
}
