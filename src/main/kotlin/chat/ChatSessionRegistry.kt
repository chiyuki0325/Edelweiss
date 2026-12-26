package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.runtime.WorkspaceCatalog
import java.nio.file.Path
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope

/** 平台连接建立前启动各会话并恢复历史，平台停止接收事件后排空各会话队列。 */
class ChatSessionRegistry(
    private val chats: Map<String, ChatConfig>,
    adapters: Map<String, Adapter>,
    private val eventRepository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val databasePath: Path,
    private val agentRegistry: AgentRegistry,
    private val systemOneClient: SystemOneClient? = null,
    private val jsBridge: JsBridgeClient? = null,
    private val webHttpClient: HttpClient,
    private val mediaCache: MediaCache,
    private val instantViewImages: TelegramInstantViewImageRepository,
    private val mediaDescriber: MediaDescriber? = null,
    private val blockedUsers: BlockedUserPolicy,
    private val models: Map<String, ModelConfig> = emptyMap(),
    private val mcpManager: McpClientManager,
    private val inspectorLink: ((String) -> String)? = null,
) {
    private val adapters: Map<String, Adapter> = adapters.toMap()
    val workspaces = WorkspaceCatalog(chats.mapValues { it.value.runtime })

    @Volatile
    private var sessions: Map<String, ChatSession> = emptyMap()

    val all: Collection<ChatSession> get() = sessions.values
    val isRunning: Boolean get() = sessions.isNotEmpty()

    fun find(chatId: String): ChatSession? = sessions[chatId]

    @Synchronized
    fun start() {
        if (isRunning || chats.isEmpty()) return
        val activeSessions = chats.mapValues { (chatId, chatConfig) ->
            ChatSession(
                adapter = requireNotNull(adapters[chatId]) { "Unknown adapter for chat '$chatId'" },
                chatConfig = chatConfig,
                workspaceRuntime = workspaces.forChat(chatId),
                inspectorLink = inspectorLink,
                blockedUsers = blockedUsers,
                repository = eventRepository,
                modeRepository = modeRepository,
                databasePath = databasePath,
                agentRegistry = agentRegistry,
                systemOneClient = systemOneClient,
                jsBridge = jsBridge,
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

        sessions = activeSessions
    }

    @Synchronized
    fun stop() {
        if (!isRunning) return
        val activeSessions = sessions
        try {
            runBlocking(Dispatchers.IO) {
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
        }
    }
}
