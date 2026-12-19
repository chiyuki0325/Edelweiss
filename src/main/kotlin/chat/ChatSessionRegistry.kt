package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import io.ktor.client.HttpClient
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
import kotlinx.coroutines.supervisorScope
import org.slf4j.LoggerFactory

/**
 * 持有并管理所有已配置 [ChatSession] 的注册表，同时负责启停会话并将平台事件与 typing 信号路由到对应会话。
 *
 * 平台事件流没有 replay，因此 [start] 必须在各 [PlatformClient] 建立连接之前调用，
 * 确保历史恢复和实时流订阅已经就绪；关闭时顺序相反，平台 Client 停止产出事件后再调用 [stop] 排空各会话队列。
 */
class ChatSessionRegistry(
    private val chats: Map<String, ChatConfig>,
    private val clients: List<PlatformClient>,
    adapters: Map<String, Adapter>,
    private val eventRepository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val agentRegistry: AgentRegistry,
    private val workspaceRuntime: WorkspaceRuntime,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val systemOneClient: SystemOneClient? = null,
    private val webHttpClient: HttpClient,
    private val mediaCache: MediaCache,
    private val instantViewImages: TelegramInstantViewImageRepository,
    private val mediaDescriber: MediaDescriber? = null,
    private val blockedUsers: BlockedUserPolicy,
    private val models: Map<String, ModelConfig> = emptyMap(),
    private val mcpManager: McpClientManager,
) {
    private val adapters: Map<String, Adapter> = adapters.toMap()
    private val logger = LoggerFactory.getLogger(javaClass)

    private var scope: CoroutineScope? = null
    @Volatile
    private var sessions: Map<String, ChatSession> = emptyMap()
    private var subscriptions: List<Job> = emptyList()
    @Volatile
    private var running = false

    val all: Collection<ChatSession> get() = sessions.values

    fun find(chatId: String): ChatSession? = sessions[chatId]

    val isRunning: Boolean get() = running

    @Synchronized
    fun start() {
        if (running || chats.isEmpty()) return
        val activeSessions = chats.mapValues { (chatId, chatConfig) ->
            ChatSession(
                adapter = requireNotNull(adapters[chatId]) { "Unknown adapter for chat '$chatId'" },
                chatConfig = chatConfig,
                blockedUsers = blockedUsers,
                repository = eventRepository,
                modeRepository = modeRepository,
                agentRegistry = agentRegistry,
                workspaceRuntime = workspaceRuntime,
                outputLimiter = outputLimiter,
                systemOneClient = systemOneClient,
                webHttpClient = webHttpClient,
                mediaCache = mediaCache,
                instantViewImages = instantViewImages,
                mediaDescriber = mediaDescriber,
                modelName = models.getValue(chatConfig.model).model,
                toolChoice = models[chatConfig.model]?.toolChoice,
                mcpManager = mcpManager,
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
        subscriptions = clients.flatMap { client ->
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
    fun stop() {
        if (scope == null) return
        val activeSessions = sessions
        try {
            runBlocking(Dispatchers.IO) {
                subscriptions.forEach { it.cancel() }
                subscriptions.joinAll()
                // 每个会话的 stop 会等消费队列排空、再由 Agent 关闭等后台进程退出，是阻塞等待。
                // 必须在 IO 线程池上并发，否则 runBlocking 的单线程事件循环被第一个会话堵死，耗时仍随会话数线性增长。
                supervisorScope {
                    activeSessions.values.forEach { session -> launch { runCatching { session.stop() } } }
                }
            }
        } finally {
            runBlocking(Dispatchers.IO) {
                supervisorScope {
                    activeSessions.values.forEach { session -> launch { runCatching { session.close() } } }
                }
            }
            sessions = emptyMap()
            scope?.cancel()
            scope = null
            subscriptions = emptyList()
            running = false
        }
    }
}
