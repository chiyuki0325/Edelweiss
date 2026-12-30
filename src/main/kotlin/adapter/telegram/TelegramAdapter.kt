package ink.chyk.edelweiss.adapter.telegram

import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.media.MediaCache
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

open class TelegramAdapter(
    override val chatId: String,
    final override val client: TelegramClient,
) : MessageEditAdapter, ReactionAdapter, TypingAdapter, TypingPollAdapter, InstantViewAdapter, PlatformApiAdapter {
    override val platformApiSpec = PlatformApiSpec(
        description = "Call the Telegram Bot API for the current chat. Returns the API's result as JSON.",
        methodDescription = "Telegram Bot API method name in camelCase, for example getChatMember.",
        paramsDescription = "JSON object of Telegram Bot API parameters. chat_id defaults to the current chat.",
    )

    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): MessageId =
        client.sendMessage(chatId, message).messageId

    override suspend fun editMessage(messageId: MessageId, text: String): MessageEditResult =
        client.editMessage(chatId, messageId, text)

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray {
        val ref = requireNotNull(attachment.fileRef) { "Missing Telegram file reference" }
        val refChatId = ref["chatId"]?.jsonPrimitive?.content
        require(refChatId == chatId.removePrefix("telegram:")) {
            "Telegram file reference belongs to another chat"
        }
        val hash = attachment.mediaId
        require(hash != null || !ref["mediaKey"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
            "The archived Telegram attachment has no verifiable media identity."
        }
        val bytes = client.downloadMedia(ref)
        check(hash == null || MediaCache.sha256(bytes) == hash) {
            "The downloaded file does not match the archived attachment."
        }
        return bytes
    }

    override fun normalizeReactionEmoji(emoji: String): String =
        if (emoji == "❤\uFE0F") "❤" else emoji

    override suspend fun sendReaction(messageId: String, emoji: String) =
        client.sendReaction(chatId, messageId, emoji)

    override suspend fun availableReactionEmojis(): List<String> =
        client.getAvailableReactions(chatId)

    override suspend fun sendTyping() = client.sendTyping(chatId)

    override fun setTypingPoll(enabled: Boolean) = client.setTypingPoll(chatId, enabled)

    override suspend fun fetchInstantView(url: String): InstantViewPage? = client.fetchInstantView(url)

    override suspend fun downloadInstantViewPhoto(pageUrl: String, photoId: String): ByteArray =
        client.downloadInstantViewPhoto(pageUrl, photoId)

    override suspend fun callPlatformApi(method: String, params: JsonObject): JsonElement =
        client.callPlatformApi(chatId, method, params)
}

class TelegramGroupAdapter(chatId: String, client: TelegramClient) : TelegramAdapter(chatId, client), HistoryAdapter {
    override suspend fun getHistory(limit: Int, beforeMessageId: String?): List<ChatEvent> =
        client.getHistory(chatId, limit, beforeMessageId)
}
