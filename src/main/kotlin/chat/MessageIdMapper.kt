package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.chat.persistence.ChatEventRepository

/** 支持原生 API 的适配器始终使用平台 ID，工具开关不影响历史引用。 */
class MessageIdMapper(val chatId: String, val usesShortIds: Boolean) {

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
