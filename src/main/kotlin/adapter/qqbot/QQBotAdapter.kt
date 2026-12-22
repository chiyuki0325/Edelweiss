package ink.chyk.edelweiss.adapter.qqbot

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatUser

/**
 * 绑定一个 QQ 单聊或群聊的 Adapter。
 *
 * QQ 官方 API 没有群聊 / 单聊的历史消息查询；当前只接入基础收发和媒体下载，
 * 反应、编辑、撤回和输入状态都还没有接入。
 */
class QQBotAdapter(
    override val chatId: String,
    override val client: QQBotClient,
) : Adapter {
    override suspend fun getMe(): ChatUser = client.getMe()

    override suspend fun getTitle(): String = client.getChatTitle(chatId)

    override suspend fun sendMessage(message: OutgoingMessage): String =
        client.sendMessage(chatId, message)

    override suspend fun downloadMedia(attachment: ChatAttachment): ByteArray =
        client.downloadMedia(attachment)
}
