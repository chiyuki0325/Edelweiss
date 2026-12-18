package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload

/**
 * 按 chat 配置的屏蔽用户名单。
 *
 * 被屏蔽发送者的普通消息脱敏成 [ChatEventPayload.BlockedMessage]，编辑和反应直接丢弃；
 * 其余事件原样通过。
 */
class BlockedUserPolicy(blockedUserIdsByChat: Map<String, Collection<String>>) {
    private val blockedUserIdsByChat: Map<String, Set<String>> =
        blockedUserIdsByChat.mapValues { (_, userIds) -> userIds.toSet() }

    fun isBlocked(chatId: String, userId: String?): Boolean =
        userId != null && userId in blockedUserIdsByChat[chatId].orEmpty()

    /** 返回 null 表示这条事件应丢弃。 */
    fun redact(event: ChatEvent): ChatEvent? = when (val payload = event.payload) {
        is ChatEventPayload.Message ->
            if (isBlocked(event.chatId, payload.sender?.id)) {
                event.copy(payload = ChatEventPayload.BlockedMessage(payload.messageId))
            } else {
                event
            }

        is ChatEventPayload.Edit ->
            if (isBlocked(event.chatId, payload.sender?.id)) null else event

        is ChatEventPayload.Reaction ->
            if (isBlocked(event.chatId, payload.sender?.id)) null else event

        else -> event
    }
}
