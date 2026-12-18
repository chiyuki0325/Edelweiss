package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.*
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatUser
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

open class OneBotAdapter(
    override val chatId: String,
    protected val client: OneBotClient,
) : Adapter, PlatformApiAdapter {
    override val platformApiSpec = PlatformApiSpec(
        description = "Call the OneBot 11 API for the current chat. Returns the API data as JSON.",
        methodDescription = "OneBot 11 action name in snake_case, for example get_group_member_list.",
        paramsDescription = "JSON object of OneBot 11 action parameters. group_id or user_id defaults to the current chat.",
    )

    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): MessageId =
        client.sendMessage(chatId, message)

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray =
        client.downloadMedia(attachment)

    override suspend fun callPlatformApi(method: String, params: JsonObject): JsonElement =
        client.callPlatformApi(chatId, method, params)
}

class OneBotGroupAdapter(chatId: String, client: OneBotClient) : OneBotAdapter(chatId, client), HistoryAdapter {
    override suspend fun getHistory(limit: Int, beforeMessageId: String?): List<ChatEvent> =
        client.getHistory(chatId, limit, beforeMessageId)
}
