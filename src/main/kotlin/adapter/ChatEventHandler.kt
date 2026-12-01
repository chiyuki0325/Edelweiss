package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import org.slf4j.LoggerFactory

/**
 * chat事件消费者的临时接口。
 *
 * TODO：待设计。目前只是大模型生成的骨架，用于接通适配器事件消费链路，
 * 尚未确定agent层的消费接口与职责边界。
 */
interface ChatEventHandler {
    val chatId: String
    suspend fun handle(event: ChatEvent)
}

class LoggingChatEventHandler(private val adapter: Adapter) : ChatEventHandler {
    private val logger = LoggerFactory.getLogger(javaClass)
    override val chatId: String get() = adapter.chatId

    override suspend fun handle(event: ChatEvent) {
        val payload = event.payload
        val messageId = when (payload) {
            is ChatEventPayload.Message -> payload.messageId
            is ChatEventPayload.Edit -> payload.messageId
            is ChatEventPayload.BlockedMessage -> payload.messageId
            is ChatEventPayload.Reaction -> payload.messageId
            else -> null
        }
        val sender = when (payload) {
            is ChatEventPayload.Message -> payload.sender
            is ChatEventPayload.Edit -> payload.sender
            is ChatEventPayload.Reaction -> payload.sender
            is ChatEventPayload.Service -> payload.actor
            else -> null
        }
        logger.info(
            "Chat event consumed: chatId={} type={} messageId={} senderId={} isMyself={} isSelfSent={}",
            adapter.chatId, payload::class.simpleName, messageId, sender?.id,
            (payload as? ChatEventPayload.Message)?.isMyself,
            (payload as? ChatEventPayload.Message)?.isSelfSent,
        )
    }
}
