package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatUser

open class OneBotAdapter(
    override val chatId: String,
    protected val client: OneBotClient,
) : Adapter {
    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): MessageId =
        client.sendMessage(chatId, message)

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray =
        client.downloadMedia(chatId, attachment)
}

class OneBotGroupAdapter(chatId: String, client: OneBotClient) : OneBotAdapter(chatId, client), HistoryAdapter {
    override suspend fun getHistory(limit: Int, beforeMessageId: String?): List<ChatEvent> =
        client.getHistory(chatId, limit, beforeMessageId)
}
