package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.AdapterRegistry
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.ContextCompactor
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.SmartLifecycle

/**
 * 持有并管理所有已配置 [ChatSession] 的单例注册表，同时负责启停会话并将平台事件与 typing 信号路由到对应会话。
 *
 * 平台事件流没有 replay，因此本注册表的 phase(0) 早于各 [PlatformClient] (100)，
 * 确保连接建立前已完成所有会话的历史恢复并订阅实时流；关闭时顺序相反，
 * 平台 Client 停止产出事件后再排空各会话队列并关闭调度器。
 *
 * Client 通过 [ObjectProvider] 在启动阶段取得，避免 Spring 因直接 Bean 依赖优先启动 Client。
 */
class ChatSessionRegistry(
    private val chats: Map<String, ChatConfig>,
    private val clients: ObjectProvider<PlatformClient>,
    private val adapterRegistry: AdapterRegistry,
    private val eventRepository: ChatEventRepository,
    private val compactionRepository: AgentCompactionRepository,
    private val agentRegistry: AgentRegistry,
    private val contextCompactor: ContextCompactor,
    private val toolProvider: ChatToolProvider = ChatToolProvider { emptyList() },
) : SmartLifecycle {
    private val logger = LoggerFactory.getLogger(javaClass)

    private var scope: CoroutineScope? = null
    @Volatile
    private var sessions: Map<String, ChatSession> = emptyMap()
    private var subscriptions: List<Job> = emptyList()
    @Volatile
    private var running = false

    val all: Collection<ChatSession> get() = sessions.values

    fun find(chatId: String): ChatSession? = sessions[chatId]

    override fun isRunning(): Boolean = running
    override fun isAutoStartup(): Boolean = chats.isNotEmpty()
    override fun getPhase(): Int = 0

    @Synchronized
    override fun start() {
        if (running || chats.isEmpty()) return
        val activeSessions = chats.mapValues { (chatId, chatConfig) ->
            val adapter = adapterRegistry.resolve(chatId)
            ChatSession(
                adapter = adapter,
                chatConfig = chatConfig,
                repository = eventRepository,
                compactions = compactionRepository,
                agentRegistry = agentRegistry,
                contextCompactor = contextCompactor,
                tools = toolProvider.createTools(ChatToolContext(adapter, chatConfig)),
            )
        }
        try {
            runBlocking {
                activeSessions.values.forEach { it.start() }
            }
        } catch (error: Throwable) {
            activeSessions.values.forEach { it.close() }
            throw error
        }

        val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        sessions = activeSessions
        scope = activeScope

        // 平台事件流没有 replay；订阅必须在建立连接前就绪，否则启动期间的消息只会入库而无人消费。
        subscriptions = clients.orderedStream().toList().flatMap { client ->
            buildList {
                add(
                    activeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            client.events.collect { stored ->
                                val session = activeSessions[stored.event.chatId] ?: return@collect
                                if (!session.enqueue(stored)) {
                                    logger.error(
                                        "Chat event queue full: chatId={} eventId={} receivedAt={}; event remains in the event store",
                                        stored.event.chatId, stored.id, stored.event.receivedAt,
                                    )
                                }
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            logger.error("Platform event subscription stopped: client={}", client.javaClass.simpleName)
                        }
                    },
                )
                if (client is TelegramClient) {
                    add(
                        activeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                client.typing.collect { typing ->
                                    activeSessions[typing.chatId]?.onTyping(typing.userId)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                logger.error("Telegram typing subscription stopped")
                            }
                        },
                    )
                }
            }
        }
        running = true
    }

    @Synchronized
    override fun stop() {
        if (scope == null) return
        val activeSessions = sessions
        try {
            runBlocking {
                subscriptions.forEach { it.cancel() }
                subscriptions.joinAll()
                activeSessions.values.forEach { it.stop() }
            }
        } finally {
            activeSessions.values.forEach { it.close() }
            sessions = emptyMap()
            scope?.cancel()
            scope = null
            subscriptions = emptyList()
            running = false
        }
    }
}
