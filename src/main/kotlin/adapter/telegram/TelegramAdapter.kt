package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatUser
import kotlinx.serialization.json.jsonPrimitive

open class TelegramAdapter(
    override val chatId: String,
    protected val client: TelegramClient,
) : ReactionAdapter, TypingAdapter, TypingPollAdapter, InstantViewAdapter {
    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): MessageId =
        client.sendMessage(chatId, message).messageId

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray {
        val ref = requireNotNull(attachment.fileRef) { "Missing Telegram file reference" }
        val refChatId = ref["chatId"]?.jsonPrimitive?.content
        val messageId = ref["messageId"]?.jsonPrimitive?.content
        require(refChatId == chatId.removePrefix("telegram:") && messageId != null) {
            "Telegram file reference belongs to another chat"
        }
        return client.downloadMedia(refChatId, messageId)
    }

    override suspend fun sendReaction(messageId: String, emoji: String) =
        client.sendReaction(chatId, messageId, emoji)

    override suspend fun availableReactionEmojis(): List<String> =
        client.getAvailableReactions(chatId)

    override suspend fun sendTyping() = client.sendTyping(chatId)

    override fun setTypingPoll(enabled: Boolean) = client.setTypingPoll(chatId, enabled)

    override suspend fun fetchInstantView(url: String): InstantViewPage? = client.fetchInstantView(url)

    override suspend fun downloadInstantViewPhoto(pageUrl: String, photoId: String): ByteArray =
        client.downloadInstantViewPhoto(pageUrl, photoId)
}

class TelegramGroupAdapter(chatId: String, client: TelegramClient) : TelegramAdapter(chatId, client), HistoryAdapter {
    override suspend fun getHistory(limit: Int, beforeMessageId: String?): List<ChatEvent> =
        client.getHistory(chatId, limit, beforeMessageId)
}
