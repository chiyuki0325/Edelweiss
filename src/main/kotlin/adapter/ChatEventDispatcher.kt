package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.session.ChatSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import org.springframework.beans.factory.ObjectProvider
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle

/**
 * 将平台事件按chat分发到独立队列，交给对应会话顺序更新上下文。
 *
 * 平台事件流没有replay，因此分发器的phase早于Client，确保连接建立前已恢复历史并订阅实时流；
 * 关闭时顺序相反，Client停止产生事件后再排空消费队列。
 *
 * Client和会话通过Provider在启动阶段取得，避免直接注入形成生命周期依赖，
 * 让Spring因依赖关系优先启动Client，打乱上述顺序。
 */
class ChatEventDispatcher(
    private val chats: Map<String, ChatConfig>,
    private val clients: ObjectProvider<PlatformClient>,
    private val sessions: ObjectProvider<ChatSession>,
) : SmartLifecycle {
    private val logger = LoggerFactory.getLogger(javaClass)

    private var scope: CoroutineScope? = null
    private var queues: Map<String, Channel<ChatEvent>> = emptyMap()
    private var consumers: List<Job> = emptyList()
    private var subscriptions: List<Job> = emptyList()
    @Volatile private var running = false

    override fun isRunning(): Boolean = running
    override fun isAutoStartup(): Boolean = chats.isNotEmpty()
    override fun getPhase(): Int = 0

    @Synchronized
    override fun start() {
        if (running || chats.isEmpty()) return
        val chatSessions = sessions.orderedStream().toList().associateBy { it.chatId }
        require(chatSessions.keys == chats.keys) { "Each configured chat requires a session" }
        runBlocking {
            chatSessions.values.forEach { it.restore() }
        }
        val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = activeScope
        queues = chats.mapValues { Channel(it.value.eventQueueCapacity) }
        consumers = chatSessions.map { (chatId, session) ->
            val queue = queues.getValue(chatId)
            activeScope.launch {
                for (event in queue) {
                    try {
                        session.applyEvent(event)
                        val message = event.payload
                        if (message is ChatEventPayload.Message && logger.isInfoEnabled) {
                            val text = message.content.plainText()
                            val preview = if (text.length > 100) text.take(100) + "..." else text
                            logger.info(
                                "New chat message: chatId={} messageId={} senderId={} isMyself={} isSelfSent={} text={} length={}",
                                chatId, message.messageId, message.sender?.id, message.isMyself, message.isSelfSent,
                                Json.encodeToString(preview), text.length,
                            )
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        logger.error(
                            "Chat session update failed: chatId={} receivedAt={}; event remains in the event store",
                            chatId, event.receivedAt,
                        )
                    }
                }
            }
        }
        // 平台事件流没有replay；订阅必须在建立连接前就绪，否则启动期间的消息只会入库而无人消费。
        subscriptions = clients.orderedStream().toList().map { client ->
            activeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    client.events.collect { event ->
                        val queue = queues[event.chatId]
                        if (queue != null) {
                            if (queue.trySend(event).isFailure) {
                                logger.error(
                                    "Chat event queue full: chatId={} receivedAt={}; event remains in the event store",
                                    event.chatId, event.receivedAt,
                                )
                            }
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    logger.error("Platform event subscription stopped: client={}", client.javaClass.simpleName)
                }
            }
        }
        running = true
    }

    @Synchronized
    override fun stop() {
        if (scope == null) return
        try {
            runBlocking {
                subscriptions.forEach { it.cancel() }
                subscriptions.joinAll()
                queues.values.forEach { it.close() }
                if (withTimeoutOrNull(5_000) { consumers.joinAll() } == null) {
                    logger.warn("Chat consumers did not drain within the shutdown timeout")
                }
                scope?.cancel()
                consumers.joinAll()
            }
        } finally {
            scope?.cancel()
            scope = null
            queues = emptyMap()
            consumers = emptyList()
            subscriptions = emptyList()
            running = false
        }
    }
}
