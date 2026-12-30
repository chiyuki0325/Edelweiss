package ink.chyk.edelweiss

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.InboundMediaProcessor
import ink.chyk.edelweiss.adapter.PlatformClient
import ink.chyk.edelweiss.adapter.chatPlatform
import ink.chyk.edelweiss.adapter.onebot.OneBotAdapter
import ink.chyk.edelweiss.adapter.onebot.OneBotClient
import ink.chyk.edelweiss.adapter.onebot.OneBotGroupAdapter
import ink.chyk.edelweiss.adapter.onebot.persistence.OneBotInboxRepository
import ink.chyk.edelweiss.adapter.qqbot.QQBotAdapter
import ink.chyk.edelweiss.adapter.qqbot.QQBotClient
import ink.chyk.edelweiss.adapter.telegram.TelegramAdapter
import ink.chyk.edelweiss.adapter.telegram.TelegramClient
import ink.chyk.edelweiss.adapter.telegram.TelegramGroupAdapter
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentRunRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.chat.ChatSessionRegistry
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.inspector.InspectorAuth
import ink.chyk.edelweiss.inspector.InspectorEvents
import ink.chyk.edelweiss.inspector.InspectorServer
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.integrations.mcp.mcpHttpClient
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.persistence.ModelRequestLog
import ink.chyk.edelweiss.llm.persistence.ModelRequestRepository
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.media.VisionAgentRunner
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.tools.web.webHttpClient
import io.ktor.client.HttpClient
import java.net.Proxy
import kotlin.io.path.Path
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory

/**
 * 应用的集中式手写装配与生命周期入口。
 *
 * 按依赖自底向上构造全部单例，并在 [start] / [close] 中显式控制启停顺序：
 * 启动时拉起媒体缓存的后台定时清理，再恢复聊天历史并启动会话，最后建立平台连接；
 * 关闭时严格按相反顺序停止平台连接、排空会话队列并释放 Agent 与 HTTP 资源。
 */
class EdelweissApp(
    val config: AppConfig,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)

    val database: Database = openDatabase(
        config.database, Path(config.mediaCache.dir),
        legacyAppendOnly = config.chats.filterValues { !it.projectionEnabled }.keys,
    )
    val sequences: SequenceRepository = SequenceRepository(database)
    private val blockedUsers = BlockedUserPolicy(
        config.chats.mapValues { (_, chat) -> chat.blockedUserIds },
    )
    val chatEvents: ChatEventRepository = ChatEventRepository(database, sequences, blockedUsers)
    val chatModes: ChatModeRepository = ChatModeRepository(database)
    val agentSteps: AgentStepRepository = AgentStepRepository(database)
    val agentProgress: AgentProgressRepository = AgentProgressRepository(database, sequences)
    val oneBotInbox: OneBotInboxRepository = OneBotInboxRepository(database)
    val mediaDescriptions: MediaDescriptionRepository = MediaDescriptionRepository(database)
    private val inspectorEvents = config.inspector?.takeIf { it.enabled }?.let { InspectorEvents(this) }
    val agentRuns = AgentRunRepository(database, inspectorEvents?.let { it::issueRecorded })
    val modelRequests = ModelRequestRepository(database)
    val agentCompactions: AgentCompactionRepository = AgentCompactionRepository(database)
    val backgroundTaskRepository: BackgroundTaskRepository = BackgroundTaskRepository(database, sequences)
    val runtimeEvents: RuntimeEventRepository = RuntimeEventRepository(database, sequences)
    val agentMessages: AgentMessageRepository = AgentMessageRepository(database, sequences)
    val instantViewImages: TelegramInstantViewImageRepository = TelegramInstantViewImageRepository(database)

    private val llmHttpClients = mutableMapOf<Proxy?, HttpClient>()
    val webHttpClient: HttpClient = webHttpClient(proxy = config.toolProxy)
    val mcpHttpClient: HttpClient = mcpHttpClient(proxy = config.toolProxy)
    val jsBridge = (config.jsBridge ?: config.telegram?.takeIf {
        config.chats.keys.any { it.startsWith("telegram:") }
    })?.let(::JsBridgeClient)
    val llms: Map<String, LlmApi>
    val systemOneClient: SystemOneClient?
    val mcpManager: McpClientManager

    val mediaCache: MediaCache
    val agentRegistry: AgentRegistry
    val visionAgentRunner: VisionAgentRunner
    val mediaDescriber: MediaDescriber
    val inboundMediaProcessor: InboundMediaProcessor
    val platformClients: List<PlatformClient>
    val adapters: Map<String, Adapter>

    val chatSessionRegistry: ChatSessionRegistry
    private val inspector: InspectorServer?

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    private var mediaCacheCleanupScope: CoroutineScope? = null

    val isRunning: Boolean get() = started && !closed

    init {
        try {
            fun modelClient(proxy: Proxy?) = llmHttpClients.getOrPut(proxy) { llmHttpClient(proxy = proxy) }

            val auth = config.inspector?.takeIf { it.enabled }?.let { InspectorAuth(it) }
            llms = config.models.mapValues { (modelKey, model) ->
                LlmApi.from(
                    model = model,
                    transport = SseHttpTransport(modelClient(model.proxy)),
                    json = LlmJson,
                    requestLog = ModelRequestLog(database, modelKey, onChange = inspectorEvents?.let { it::modelChanged }),
                )
            }
            systemOneClient = config.systemOne?.let { SystemOneClient(it, modelClient(it.proxy), LlmJson) }
            mcpManager = McpClientManager(
                servers = config.chats.values
                    .flatMap { it.mcpServers }
                    .distinct()
                    .associateWith { config.mcpServers.getValue(it) },
                httpClient = mcpHttpClient,
            )

            mediaCache = MediaCache(Path(config.mediaCache.dir), config.mediaCache.ttl)
            agentRegistry = AgentRegistry(
                llms = llms,
                stepRepository = agentSteps,
                runRepository = agentRuns,
                progressRepository = agentProgress,
                compactionRepository = agentCompactions,
                backgroundTaskRepository = backgroundTaskRepository,
                runtimeEventRepository = runtimeEvents,
                mailboxStore = agentMessages,
                sequencer = sequences,
                pools = config.agentPoolSize,
                onCreated = inspectorEvents?.let { it::observe },
            )
            visionAgentRunner = VisionAgentRunner(agentRegistry)
            val promptRenderers = config.chats.mapValues { (_, chat) ->
                PromptRenderer.forChat(chat.promptOverrideDir)
            }
            mediaDescriber = MediaDescriber(
                visionAgentRunner = visionAgentRunner,
                descriptions = mediaDescriptions,
                promptRenderers = promptRenderers,
            )
            inboundMediaProcessor = InboundMediaProcessor(
                chats = config.chats,
                mediaCache = mediaCache,
                mediaDescriptions = mediaDescriptions,
                mediaDescriber = mediaDescriber,
            )
            val (clients, chatAdapters) = buildPlatforms()
            platformClients = clients
            adapters = chatAdapters

            chatSessionRegistry = ChatSessionRegistry(
                inspectorLink = auth?.let { it::link },
                chats = config.chats,
                adapters = adapters,
                eventRepository = chatEvents,
                modeRepository = chatModes,
                databasePath = Path(config.database.path),
                agentRegistry = agentRegistry,
                systemOneClient = systemOneClient,
                jsBridge = jsBridge,
                webHttpClient = webHttpClient,
                mediaCache = mediaCache,
                instantViewImages = instantViewImages,
                mediaDescriber = mediaDescriber,
                blockedUsers = blockedUsers,
                models = config.models,
                mcpManager = mcpManager,
            )
            inspector = auth?.let { InspectorServer(this, it, requireNotNull(inspectorEvents)) }
        } catch (error: Throwable) {
            closeHttpClients()
            throw error
        }
    }

    @Synchronized
    fun start() {
        check(!closed) { "EdelweissApp is closed" }
        if (started) return

        // 1. 启动会话前先把上次进程遗留的未完成后台任务标为 INTERRUPTED，避免卡在 RUNNING 状态
        val interruptedTasks = runBlocking {
            agentRuns.interruptPending()
            modelRequests.interruptPending()
            backgroundTaskRepository.markRunningAsInterrupted(
                completedAt = Clock.System.now(),
                summary = "Task interrupted: runtime restarted.",
            )
        }
        if (interruptedTasks > 0) {
            logger.info("Marked {} unfinished background task(s) as interrupted on startup", interruptedTasks)
        }

        // 2. 连接 MCP server；工具清单在启动时定下来，连不上的 server 只记日志
        runBlocking { mcpManager.connect() }

        // 3. 平台连接开始接收事件前，各会话需要完成历史恢复并准备好调度队列
        chatSessionRegistry.start()

        // 4. 建立各启用平台的连接
        val startedClients = mutableListOf<PlatformClient>()
        try {
            for (client in platformClients) {
                client.start()
                startedClients += client
            }
            jsBridge?.start()
            inspector?.start()
        } catch (error: Throwable) {
            jsBridge?.stop()
            startedClients.asReversed().forEach { client ->
                runCatching { client.stop() }.onFailure {
                    logger.warn("Failed to roll back platform client {}: {}", client.javaClass.simpleName, it.message)
                }
            }
            runCatching { chatSessionRegistry.stop() }.onFailure {
                logger.warn("Failed to roll back ChatSessionRegistry: {}", it.message)
            }
            throw error
        }

        // 5. 平台连接全部就绪后，启动媒体缓存后台定时清理
        mediaCacheCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope ->
            scope.launch {
                while (isActive) {
                    try {
                        val removed = mediaCache.cleanup()
                        if (removed > 0) {
                            logger.info("MediaCache periodic cleanup removed {} expired entries", removed)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        logger.warn("MediaCache periodic cleanup failed", error)
                    }
                    delay(MediaCache.cleanupInterval)
                }
            }
        }

        started = true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        started = false

        runCatching { inspector?.close() }.onFailure { logger.warn("Failed to stop Inspector", it) }

        // 1. 停止媒体缓存的定时清理
        mediaCacheCleanupScope?.cancel()

        // 2. 先停平台客户端，停止产出新事件
        jsBridge?.stop()
        platformClients.asReversed().forEach { client ->
            runCatching { client.stop() }.onFailure {
                logger.warn("Failed to stop platform client {}: {}", client.javaClass.simpleName, it.message)
            }
        }

        // 3. 排空各会话队列、关闭会话调度器
        runCatching { chatSessionRegistry.stop() }.onFailure {
            logger.warn("Failed to stop ChatSessionRegistry: {}", it.message)
        }

        // 4. 关闭全部存活 Agent（含临时媒体 Agent）与后台任务（回收运行中的子进程树）
        runCatching { agentRegistry.close() }.onFailure {
            logger.warn("Failed to close AgentRegistry: {}", it.message)
        }

        // 5. 断开 MCP 连接（回收 stdio 子进程）
        runCatching { mcpManager.close() }.onFailure {
            logger.warn("Failed to close MCP connections: {}", it.message)
        }

        // 6. 释放共享 HTTP 客户端资源
        closeHttpClients()
    }

    private fun closeHttpClients() {
        jsBridge?.close()
        for (client in llmHttpClients.values + webHttpClient + mcpHttpClient) {
            runCatching { client.close() }.onFailure {
                logger.warn("Failed to close HttpClient: {}", it.message)
            }
        }
    }

    private suspend fun acceptEvent(event: ChatEvent, acknowledge: () -> Unit = {}) {
        val session = requireNotNull(chatSessionRegistry.find(event.chatId)) { "Unknown chat: ${event.chatId}" }
        session.accept(event, acknowledge)
    }

    private fun buildPlatforms(): Pair<List<PlatformClient>, Map<String, Adapter>> {
        val clients = mutableListOf<PlatformClient>()
        val chatAdapters = LinkedHashMap<String, Adapter>(config.chats.size)
        for ((platform, chatIds) in config.chats.keys.groupBy(::chatPlatform)) {
            when (platform) {
                "telegram" -> {
                    val client = TelegramClient(
                        bridge = requireNotNull(jsBridge) { "Telegram chats require jsBridge configuration" },
                        allowedChats = chatIds.toSet(),
                        accept = ::acceptEvent,
                        onTyping = { chatId, userId -> chatSessionRegistry.find(chatId)?.onTyping(userId) },
                        blockedUsers = blockedUsers,
                        mediaProcessor = inboundMediaProcessor,
                    )
                    clients += client
                    for (chatId in chatIds) {
                        chatAdapters[chatId] = if (chatId.startsWith("telegram:-")) {
                            TelegramGroupAdapter(chatId, client)
                        } else {
                            TelegramAdapter(chatId, client)
                        }
                    }
                }

                "onebot" -> {
                    val settings = requireNotNull(config.onebot) { "OneBot chats require onebot configuration" }
                    val client = OneBotClient(
                        config = settings,
                        allowedChats = chatIds.toSet(),
                        inbox = oneBotInbox,
                        accept = ::acceptEvent,
                        blockedUsers = blockedUsers,
                        mediaProcessor = inboundMediaProcessor,
                    )
                    clients += client
                    for (chatId in chatIds) {
                        chatAdapters[chatId] = if (chatId.startsWith("onebot:private:")) {
                            OneBotAdapter(chatId, client)
                        } else {
                            OneBotGroupAdapter(chatId, client)
                        }
                    }
                }

                "qqbot" -> {
                    val settings = requireNotNull(config.qqbot) { "QQBot chats require qqbot configuration" }
                    val client = QQBotClient(
                        config = settings,
                        allowedChats = chatIds.toSet(),
                        accept = ::acceptEvent,
                        blockedUsers = blockedUsers,
                        mediaProcessor = inboundMediaProcessor,
                    )
                    clients += client
                    for (chatId in chatIds) {
                        chatAdapters[chatId] = QQBotAdapter(chatId, client)
                    }
                }

                else -> error("Unknown platform: $platform")
            }
        }
        return clients to chatAdapters
    }
}
