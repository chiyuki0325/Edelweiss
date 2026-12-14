package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatUser

open class TelegramAdapter(
    override val chatId: String,
    protected val client: TelegramClient,
) : ReactionAdapter, TypingAdapter, InstantViewAdapter {
    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): MessageId =
        client.sendMessage(chatId, message).messageId

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray {
        val fileRef = requireNotNull(attachment.fileRef) { "Missing Telegram file reference" }
        require(fileRef.startsWith("$chatId/")) { "Telegram file reference belongs to another chat" }
        return client.downloadMedia(fileRef)
    }

    override suspend fun sendReaction(messageId: String, emoji: String) =
        client.sendReaction(chatId, messageId, emoji)

    override suspend fun availableReactionEmojis(): List<String> =
        client.getAvailableReactions(chatId)

    override suspend fun sendTyping() = client.sendTyping(chatId)

    override suspend fun fetchInstantView(url: String): InstantViewPage? = client.fetchInstantView(url)
}

class TelegramGroupAdapter(chatId: String, client: TelegramClient) : TelegramAdapter(chatId, client), HistoryAdapter {
    override suspend fun getHistory(limit: Int, beforeMessageId: String?): List<ChatEvent> =
        client.getHistory(chatId, limit, beforeMessageId)
}
