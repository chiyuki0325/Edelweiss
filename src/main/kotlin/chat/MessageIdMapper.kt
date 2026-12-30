package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.chat.persistence.ChatEventRepository

/** QQ 官方 Bot 用原消息的本地消息主键缩短模型看到的 ID，缺少原消息时仍可使用平台 ID。 */
class MessageIdMapper(val chatId: String) {
    val usesShortIds = chatId.startsWith("qqbot:")

    fun modelVisibleId(messageId: String, rowId: Long? = null): String = when {
        !usesShortIds -> messageId
        rowId != null -> "m$rowId"
        shortId.matches(messageId) || messageId.startsWith("~") -> "~$messageId"
        else -> messageId
    }

    suspend fun platformId(id: String, events: ChatEventRepository): String? {
        if (!usesShortIds) return id
        if (!shortId.matches(id)) return id.removePrefix("~")
        val rowId = id.substring(1).toLongOrNull() ?: return null
        return events.findMessageId(chatId, rowId)
    }

    private companion object {
        val shortId = Regex("m[0-9]+")
    }
}
