package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.TypingAdapter
import ink.chyk.edelweiss.adapter.TypingPollAdapter
import ink.chyk.edelweiss.adapter.chatPlatform
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentCompactionSpec
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.ToolOutputLimiter
import ink.chyk.edelweiss.agent.CompactableTimeline
import ink.chyk.edelweiss.agent.CompactionOutcome
import ink.chyk.edelweiss.agent.CompactionSession
import ink.chyk.edelweiss.agent.ForcedSummaryTool
import ink.chyk.edelweiss.agent.MESSAGE_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.PreparedTimelineSlice
import ink.chyk.edelweiss.agent.SubagentSpec
import ink.chyk.edelweiss.agent.TimelineEntry
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.agent.TimelineSliceCandidate
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.ChatModeRepository
import ink.chyk.edelweiss.database.repos.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.renderer.Renderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.skills.scanSkills
import ink.chyk.edelweiss.tools.chatTools
import ink.chyk.edelweiss.tools.chatToolGroups
import ink.chyk.edelweiss.tools.STAY_SILENT_REASON_ARGUMENT
import ink.chyk.edelweiss.tools.STAY_SILENT_TOOL_NAME
import ink.chyk.edelweiss.tools.sendmessage.HumanLikenessTracker
import ink.chyk.edelweiss.tools.sendmessage.SEND_MESSAGE_TOOL_NAME
import io.ktor.client.HttpClient
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds

internal const val CHAT_EVENTS_TIMELINE_KEY = "chat_events"
private const val SUBAGENT_SYSTEM_PROMPT_TEMPLATE = "subagent-system.peb.md"

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部 agent 循环。
 *
 * 构造函数零副作用，所有运行期资源（[Agent]、[ChatAgentScheduler]、协程与队列）都在 [start] 完成历史恢复后
 * 统一装配，并在 [stop] 时对称回收。运行期间由单条串行消费协程顺序处理入站 [StoredChatEvent] 与压缩检查点的投影切换，
 * 依靠事件序号游标避免重复投喂投影器。
 *
 * TODO：此文件等效于旧花的driver层，目前过于庞大（700行），有token了再拆
 */
class ChatSession(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
    private val blockedUsers: BlockedUserPolicy,
    private val repository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val agentRegistry: AgentRegistry,
    val renderer: Renderer = Renderer(nicknameOverride = chatConfig.nicknameOverride),
    private val workspaceRuntime: WorkspaceRuntime,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val systemOneClient: SystemOneClient? = null,
    private val webHttpClient: HttpClient,
    private val mediaCache: MediaCache,
    private val instantViewImages: TelegramInstantViewImageRepository,
    private val mediaDescriber: MediaDescriber? = null,
    private val modelName: String,
    private val toolChoice: ToolChoice? = null,
    private val mcpManager: McpClientManager,
    private val clock: Clock = Clock.System,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : AutoCloseable {
    /** 按压缩游标从事件历史重放出来的新投影器，以及它已经覆盖到的最大事件序号。 */
    private data class RebuiltProjection(val projector: Projector, val lastSeq: Long)

    private data class CompactionCommand(
        val projection: RebuiltProjection,
        val done: CompletableDeferred<Unit>,
    )

    // 把同生共死的运行期资源打成一个包，由 start/stop 原子切换，避免平铺多个可空字段造成状态撕裂。
    private class RunningState(
        val agent: Agent,
        val scheduler: ChatAgentScheduler,
        val scope: CoroutineScope,
        val eventQueue: Channel<StoredChatEvent>,
        val compactionCommands: Channel<CompactionCommand>,
        val notices: Channel<String>,
        val compacting: AtomicBoolean,
        val consumerJob: Job,
        val typingIndicator: WorkingTypingIndicator?,
        val removeAgentEventListener: () -> Unit,
    )

    private val logger = LoggerFactory.getLogger(javaClass)
    private val lifecycleMutex = Mutex()
    private val prompts: PromptRenderer = PromptRenderer.forChat(chatConfig.promptOverrideDir)
    /** 保护内存投影器与 [lastAppliedSeq]，并作为聊天时间线快照与串行事件循环之间的同步栅栏。 */
    private val projectionMutex = Mutex()
    private val selfUserRefreshInFlight = AtomicBoolean(false)

    /** 纯内存的最近 5 条 `send_message` 拟人化软反馈追踪器，供工具 hook 记录和尾部提示词读取。 */
    val humanLikenessTracker: HumanLikenessTracker = HumanLikenessTracker(chatConfig.humanLikeness)

    // 仅在 start 恢复与单条串行消费协程中读写：已喂入当前投影器的最大事件序号。
    private var lastAppliedSeq: Long = 0L

    private val projectionJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Volatile
    private var projector: Projector = newProjector()

    /** 聊天事件时间线；作为 AgentSpec 的外部时间线，也是压缩时切分聊天历史的唯一入口。 */
    private val chatEventTimeline = ChatEventTimeline()

    @Volatile
    private var cachedSelfUser: ChatUser? = null

    @Volatile
    private var state: RunningState? = null

    val chatId: String get() = adapter.chatId
    val agentId: String get() = "chat:$chatId"
    val projectionEnabled: Boolean get() = chatConfig.projectionEnabled
    val current: IntermediateContext get() = projector.snapshot()
    val agent: Agent? get() = state?.agent
    val scheduler: ChatAgentScheduler? get() = state?.scheduler
    val tools: List<AgentTool> get() = state?.agent?.tools.orEmpty()
    val events: ChatEventRepository get() = repository

    //region 生命周期

    /**
     * 注册并恢复本聊天的 [Agent]，随后启动调度器、串行事件循环与后台任务订阅。
     *
     * 恢复必须在进入运行态（`state != null`）之前同步完成：`ChatEventTimeline` 在 `state == null`
     * 时直接在当前协程重建投影，保证首批实时消息进入投影和 `@mention` / 回复判定前 `Projector` 已就绪。
     *
     * 历史恢复失败时直接抛错，不注册 [Agent] 也不启动任何后台协程；重复调用无副作用。
     *
     * 离线状态跨启动保留：启动时从 [modeRepository] 读出来，静默恢复，不发通知。
     *
     * 系统提示词需要的 skill 目录在这里扫描：每个聊天用自己的根目录，进程内固定，刷新需要重启。
     */
    suspend fun start() {
        lifecycleMutex.withLock {
            if (state != null) return
            humanLikenessTracker.clear()
            // 读不到模式就不注册 agent，免得留下一个没人驱动的实例
            val offline = modeRepository.load(chatId)
            val skillCatalog = scanSkills(workspaceRuntime, chatConfig.skills.root)
            val scratchpad = workspaceRuntime.config.scratchpad.trimEnd('/').ifEmpty { "/" }
            val subagentSpec = chatConfig.subagents?.takeIf { it.enabled }?.let { config ->
                SubagentSpec(
                    model = config.model,
                    systemPrompt = {
                        prompts.render(
                            SUBAGENT_SYSTEM_PROMPT_TEMPLATE,
                            mapOf("scratchpad" to scratchpad),
                        )
                    },
                    tools = { childAgent ->
                        chatToolGroups(
                            agent = childAgent,
                            session = this,
                            workspaceRuntime = workspaceRuntime,
                            outputLimiter = outputLimiter,
                            webHttpClient = webHttpClient,
                            mediaCache = mediaCache,
                            instantViewImages = instantViewImages,
                            mediaDescriber = mediaDescriber,
                            systemOneClient = systemOneClient,
                            mcpManager = mcpManager,
                        ).shared
                    },
                    maxSteps = config.maxSteps,
                    maxDepth = config.maxDepth,
                    compaction = AgentCompactionSpec(
                        maxContextTokens = chatConfig.compaction.maxContextTokens,
                        workingWindowTokens = chatConfig.compaction.workingWindowTokens,
                        forcedSummaryTool = ForcedSummaryTool(MESSAGE_AGENT_TOOL_NAME, "message"),
                    ),
                    toolOutputMaxBytes = chatConfig.tools.maxOutputBytes,
                    maxConcurrentToolCalls = chatConfig.tools.maxConcurrentCalls,
                )
            }

            val agent = agentRegistry.getOrCreate(agentId) {
                AgentSpec(
                    model = chatConfig.model,
                    chatId = chatId,
                    systemPrompt = { agent ->
                        renderPrimarySystemPrompt(
                            prompts = prompts,
                            chatId = chatId,
                            chatName = current.chatTitle.orEmpty(),
                            identityName = chatConfig.identityName,
                            modelName = modelName,
                            currentChannel = chatPlatform(chatId),
                            toolChoice = toolChoice?.name?.lowercase()?.replace('_', '-').orEmpty(),
                            projectionEnabled = projectionEnabled,
                            tools = agent.tools.map { it.name },
                            scratchpad = scratchpad,
                            skillCatalog = skillCatalog,
                        )
                    },
                    trailingPrompt = { agent -> buildTrailingPrompt(agent) },
                    externalTimelines = listOf(chatEventTimeline),
                    tools = { agent ->
                        chatTools(
                            agent = agent,
                            session = this,
                            workspaceRuntime = workspaceRuntime,
                            outputLimiter = outputLimiter,
                            webHttpClient = webHttpClient,
                            mediaCache = mediaCache,
                            instantViewImages = instantViewImages,
                            mediaDescriber = mediaDescriber,
                            systemOneClient = systemOneClient,
                            mcpManager = mcpManager,
                        )
                    },
                    toolOutputMaxBytes = chatConfig.tools.maxOutputBytes,
                    backgroundThreshold = chatConfig.tools.backgroundThreshold,
                    maxConcurrentToolCalls = chatConfig.tools.maxConcurrentCalls,
                    compaction = AgentCompactionSpec(
                        maxContextTokens = chatConfig.compaction.maxContextTokens,
                        workingWindowTokens = chatConfig.compaction.workingWindowTokens,
                        instructionPrompt = { prompts.render(COMPACTION_PROMPT_TEMPLATE) },
                        forcedSummaryTool = if (chatConfig.tools.staySilent.recordReason) {
                            ForcedSummaryTool(STAY_SILENT_TOOL_NAME, STAY_SILENT_REASON_ARGUMENT)
                        } else {
                            null
                        },
                    ),
                    evictable = false,
                    persistJournal = true,
                    trimStaleSteps = chatConfig.trimStaleSteps,
                    subagents = subagentSpec,
                )
            }
            try {
                // 此时 this.state 仍为 null，ChatEventTimeline 会在当前协程同步重建 Projector
                agent.restore()
            } catch (error: Throwable) {
                agentRegistry.remove(agentId)
                throw error
            }
            val running = createRunningState(agent)
            state = running
            if (offline) running.scheduler.goOffline()
        }
    }

    /** 停止接收新事件，等待队列在超时内排空后关闭协程、调度器并移除注册表中的 agent。 */
    suspend fun stop(drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS) {
        val running = lifecycleMutex.withLock {
            val currentState = state ?: return
            state = null
            currentState.eventQueue.close()
            currentState
        }
        try {
            if (withTimeoutOrNull(drainTimeoutMs.milliseconds) { running.consumerJob.join() } == null) {
                logger.warn("Chat session consumer did not drain within shutdown timeout: chatId={}", chatId)
            }
        } finally {
            tearDown(running)
        }
    }

    override fun close() {
        val running = state ?: return
        state = null
        running.eventQueue.close()
        tearDown(running)
    }

    private fun createRunningState(agent: Agent): RunningState {
        val scheduler = ChatAgentScheduler(
            agent = agent,
            debounce = chatConfig.debounce,
            interruptInFlight = chatConfig.interruptInFlight,
            onDebounceStateChange = { waiting -> (adapter as? TypingPollAdapter)?.setTypingPoll(waiting) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val typingIndicator = (adapter as? TypingAdapter)?.let { WorkingTypingIndicator(it, scope) }
        val removeAgentEventListener = if (typingIndicator == null) {
            {}
        } else {
            agent.addEventListener { event -> handleTypingEvent(typingIndicator, event) }
        }
        val eventQueue = Channel<StoredChatEvent>(chatConfig.eventQueueCapacity)
        val compactionCommands = Channel<CompactionCommand>(Channel.UNLIMITED)
        val notices = Channel<String>(Channel.UNLIMITED)
        lateinit var running: RunningState
        val consumerJob = scope.launch(start = CoroutineStart.LAZY) {
            runActorLoop(running)
        }
        running = RunningState(
            agent = agent,
            scheduler = scheduler,
            scope = scope,
            eventQueue = eventQueue,
            compactionCommands = compactionCommands,
            notices = notices,
            compacting = AtomicBoolean(false),
            consumerJob = consumerJob,
            typingIndicator = typingIndicator,
            removeAgentEventListener = removeAgentEventListener,
        )
        consumerJob.start()
        scope.launch {
            // 机械回复按入队顺序逐条发送，不占用串行事件循环
            for (text in notices) {
                try {
                    adapter.sendMessage(OutgoingMessage(text))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.warn("Failed to send notice: chatId={}", chatId, error)
                }
            }
        }
        return running
    }

    private fun handleTypingEvent(indicator: WorkingTypingIndicator, event: AgentEvent) {
        when (event) {
            is AgentEvent.StepCompleted ->
                indicator.onStepCompleted(event.stepNumber, event.willContinue)

            is AgentEvent.ToolCallStarted ->
                if (event.toolName == SEND_MESSAGE_TOOL_NAME) indicator.onSendMessageStarted()

            is AgentEvent.ToolCallEnded ->
                if (event.toolName == SEND_MESSAGE_TOOL_NAME) indicator.onSendMessageEnded(event.stillWorking)

            is AgentEvent.RunEnded ->
                indicator.onRunEnded()
        }
    }

    private fun tearDown(running: RunningState) {
        humanLikenessTracker.clear()
        running.typingIndicator?.close()
        running.removeAgentEventListener()
        cancelPendingCompactions(running)
        running.scope.cancel()
        running.scheduler.close()
        agentRegistry.remove(agentId)
    }

    /**
     * 本轮开头的尾部提示词。
     *
     * 「被 @ / 被回复 / 关联频道帖」这些标记来自调度器交割给本轮的原因：
     * 后台任务拉起的运行里没有聊天原因，这些标记自然为 false。
     *
     * 只在运行中调用，此时 [state] 必然存在：调度器随 RunningState 建立，agent 一停运行也就结束了。
     */
    private fun buildTrailingPrompt(agent: Agent): String {
        val scheduler = requireNotNull(state) { "Trailing prompt requested outside a running session: $chatId" }.scheduler
        val triggers = scheduler.activeRunReasons
            .filterIsInstance<ChatTrigger.Message>()
            .fold(ChatTrigger.Message()) { acc, next ->
                ChatTrigger.Message(
                    isMentioned = acc.isMentioned || next.isMentioned,
                    isReplied = acc.isReplied || next.isReplied,
                    isAssociatedChannelPost = acc.isAssociatedChannelPost || next.isAssociatedChannelPost,
                )
            }
        return renderPrimaryTrailingPrompt(
            prompts = prompts,
            now = clock.now(),
            zone = zone,
            toolChoice = toolChoice,
            isInterrupted = scheduler.isInterruptedAfterStep(),
            isMentioned = triggers.isMentioned,
            isReplied = triggers.isReplied,
            isAssociatedChannelPost = triggers.isAssociatedChannelPost,
            humanLikenessXml = humanLikenessTracker.renderXml(),
            activeBackgroundTasks = agent.activeBackgroundTasks,
        )
    }

    //endregion

    //region 外部入口

    /**
     * 非阻塞投递一条已入库的入站事件到本聊天的有界队列。
     *
     * 返回 false 表示会话未启动、已关闭或队列已满；事件仍保留在数据库事件仓库中。
     */
    fun enqueue(event: StoredChatEvent): Boolean =
        state?.eventQueue?.trySend(event)?.isSuccess == true

    /** 将平台侧的正在输入信号转发给调度器，延长防抖等待窗口；豁免列表中的用户由调度器忽略。 */
    fun onTyping(userId: String? = null) {
        if (blockedUsers.isBlocked(chatId, userId)) return
        state?.scheduler?.onTyping(userId)
    }

    //endregion

    //region 串行消费循环

    private suspend fun runActorLoop(running: RunningState) {
        try {
            while (true) {
                val keepRunning = select {
                    running.compactionCommands.onReceiveCatching { result ->
                        val command = result.getOrNull() ?: return@onReceiveCatching false
                        handleCompactionCommand(running, command)
                        true
                    }
                    running.eventQueue.onReceiveCatching { result ->
                        val stored = result.getOrNull() ?: return@onReceiveCatching false
                        handleEventSafely(running, stored)
                        true
                    }
                }
                if (!keepRunning) break
            }
        } finally {
            cancelPendingCompactions(running)
        }
    }

    private fun cancelPendingCompactions(running: RunningState) {
        running.compactionCommands.close()
        val cause = CancellationException("ChatSession stopped: $chatId")
        while (true) {
            val pending = running.compactionCommands.tryReceive().getOrNull() ?: break
            pending.done.cancel(cause)
        }
    }

    private suspend fun handleCompactionCommand(
        running: RunningState,
        command: CompactionCommand,
    ) {
        try {
            // 重建已在循环外完成，这里只换指针。读库之后才提交的事件 ID 一定更大，换完照常喂进新投影器；
            // 读库之前提交的已经包含在新投影器里，由 lastAppliedSeq 挡掉，不会重复。
            projectionMutex.withLock {
                projector = command.projection.projector
                lastAppliedSeq = command.projection.lastSeq
            }
            while (true) {
                val queued = running.eventQueue.tryReceive().getOrNull() ?: break
                handleEventSafely(running, queued)
            }
            command.done.complete(Unit)
        } catch (error: CancellationException) {
            command.done.cancel(error)
            throw error
        } catch (error: Throwable) {
            command.done.completeExceptionally(error)
        }
    }

    private suspend fun handleEventSafely(
        running: RunningState,
        stored: StoredChatEvent,
    ) {
        try {
            handleEvent(running, stored)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error(
                "Chat session update failed: chatId={} eventId={} receivedAt={}; event remains in the event store",
                chatId, stored.id, stored.event.receivedAt, error,
            )
        }
    }

    private suspend fun handleEvent(
        running: RunningState,
        stored: StoredChatEvent,
    ) {
        val event = blockedUsers.redact(stored.event) ?: return
        val effective = if (event === stored.event) stored else stored.copy(event = event)
        applyToProjection(effective)
        // 平台已产生实时事件时在后台异步预热自身身份缓存，绝不在串行事件循环里同步等待网络 RPC。
        if (cachedSelfUser == null) {
            triggerSelfUserRefresh(running)
        }
        val payload = effective.event.payload
        if (payload is ChatEventPayload.Message) {
            if (logger.isInfoEnabled) {
                val text = payload.content.plainText()
                val preview = if (text.length > 100) text.take(100) + "..." else text
                val sender = payload.sender
                logger.info(
                    "New chat message: chatId={} messageId={} senderId={} senderName={} senderUsername={} senderIsBot={} isMyself={} isSelfSent={} text={} length={}",
                    chatId, payload.messageId, sender?.id, sender?.displayName, sender?.username, sender?.isBot,
                    payload.isMyself, payload.isSelfSent,
                    Json.encodeToString(preview), text.length,
                )
            }
            if (payload.isSelfSent || payload.isMyself) {
                logger.info(
                    "Ignoring own message: chatId={} messageId={} isMyself={} isSelfSent={}",
                    chatId, payload.messageId, payload.isMyself, payload.isSelfSent,
                )
                return
            }
            val command = payload.content.firstOrNull() as? ChatContent.Command
            if (command != null) {
                if (!isAddressedToMe(command)) {
                    logger.info(
                        "Ignoring command addressed to another bot: chatId={} messageId={} command=/{} target={}",
                        chatId, payload.messageId, command.name, command.target,
                    )
                } else if (handleCommand(running, command)) {
                    return
                }
            }
            val triggers = classifyTriggers(running, payload, current, effective.seq)
            logger.info(
                "Chat message triggers: chatId={} messageId={} mentioned={} replied={} associatedChannelPost={} offline={}",
                chatId, payload.messageId, triggers.isMentioned, triggers.isReplied,
                triggers.isAssociatedChannelPost, running.scheduler.isOffline,
            )
            // 离线时只有被 @ 或被回复才唤醒：先回到在线，再照常拉起这一轮
            if (running.scheduler.isOffline && (triggers.isMentioned || triggers.isReplied)) {
                setOffline(running, offline = false)
            }
            running.scheduler.onMessage(triggers)
        }
    }

    /**
     * 命令带 `@目标` 时只处理写给自己这个 bot 的；身份未知时先等一次平台查询再判断。
     */
    private suspend fun isAddressedToMe(command: ChatContent.Command): Boolean {
        val target = command.target ?: return true
        val self = cachedSelfUser ?: resolveSelfUser() ?: return false
        return self.username?.equals(target, ignoreCase = true) == true
    }

    /**
     * 身份未知时在当前协程里等一次平台查询，结果进缓存；断连或查询失败时返回 null，这次不认。
     *
     * 只在带 `@目标` 的命令第一次出现时走到，平台 RPC 自带请求超时，不会无限等待。
     */
    private suspend fun resolveSelfUser(): ChatUser? = try {
        adapter.getMe().also { cachedSelfUser = it }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn("Failed to resolve self user: chatId={}", chatId, error)
        null
    }

    /**
     * 处理一条发给自己的命令；返回 false 表示不是已知命令，按普通消息处理。
     *
     * 状态变更在串行循环里同步完成，和后续事件的先后才是确定的；机械回复只入队，不等平台返回。
     * 离线期间只有 `/online` 会出声并解除离线，其余命令一律不响应。
     */
    private suspend fun handleCommand(running: RunningState, command: ChatContent.Command): Boolean {
        logger.info("Command received: chatId={} command=/{}", chatId, command.name)
        return when (command.name) {
            "offline" -> {
                if (!running.scheduler.isOffline) {
                    setOffline(running, offline = true)
                    running.notices.trySend(OFFLINE_NOTICE)
                }
                true
            }

            "online" -> {
                if (running.scheduler.isOffline) {
                    setOffline(running, offline = false)
                    running.notices.trySend(ONLINE_NOTICE)
                }
                true
            }

            "compact" -> {
                if (!running.scheduler.isOffline) compactInBackground(running)
                true
            }

            else -> false
        }
    }

    /** 切换离线状态：先落盘再改内存，写失败时状态不变，调用方也不会发通知。 */
    private suspend fun setOffline(running: RunningState, offline: Boolean) {
        modeRepository.save(chatId, offline)
        if (offline) running.scheduler.goOffline() else running.scheduler.goOnline()
    }

    /**
     * 手动压缩在会话协程里跑，不占用串行事件循环：聊天时间线的 `applyCheckpoint` 要投回同一个循环等结果。
     * 压缩和取快照互斥，运行中的那一轮照常进行。
     */
    private fun compactInBackground(running: RunningState) {
        running.scope.launch {
            if (!running.compacting.compareAndSet(false, true)) {
                running.notices.trySend(COMPACT_BUSY_NOTICE)
                return@launch
            }
            try {
                running.notices.trySend(COMPACT_START_NOTICE)
                running.notices.trySend(
                    when (running.agent.compact()) {
                        CompactionOutcome.Compacted -> COMPACT_DONE_NOTICE
                        CompactionOutcome.NothingToCompact -> COMPACT_NOTHING_NOTICE
                        CompactionOutcome.Failed -> COMPACT_FAILED_NOTICE
                        null -> COMPACT_FAILED_NOTICE
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.error("Manual compaction failed: chatId={}", chatId, error)
                running.notices.trySend(COMPACT_FAILED_NOTICE)
            } finally {
                running.compacting.set(false)
            }
        }
    }

    //endregion

    //region 外部世界投影

    private suspend fun applyToProjection(stored: StoredChatEvent) {
        projectionMutex.withLock {
            if (stored.seq <= lastAppliedSeq) return@withLock
            projector.accept(stored.event, stored.seq)
            lastAppliedSeq = stored.seq
        }
    }

    /** 读库并重放，不碰当前投影器；调用方决定什么时候换上。 */
    private suspend fun buildProjection(
        cursor: TimelineCursor?,
        projectionState: ChatProjectionState?,
    ): RebuiltProjection {
        val restored = newProjector(
            initialTitle = projectionState?.chatTitle,
            initialUsers = projectionState?.users.orEmpty(),
        )
        val loaded = repository.loadAfter(chatId, cursor)
        for (stored in loaded) {
            val event = blockedUsers.redact(stored.event) ?: continue
            restored.accept(event, stored.seq)
        }
        return RebuiltProjection(restored, maxOf(loaded.maxOfOrNull { it.seq } ?: 0L, cursor?.seq ?: 0L))
    }

    private fun newProjector(
        initialTitle: String? = null,
        initialUsers: Map<String, ContextUser> = emptyMap(),
    ): Projector = if (projectionEnabled) {
        FragileProjector(chatId, initialTitle, initialUsers)
    } else {
        AppendOnlyProjector(chatId, initialTitle, initialUsers)
    }

    //endregion

    //region 聊天事件时间线

    /**
     * 聊天事件时间线。
     *
     * 实时投影器留在 [ChatSession]；这里只负责把事件游标映射成压缩候选、切出待摘要条目
     * 和切点时刻的投影状态。候选估算按事件累计节点 token 的变化量：投影模式下的编辑
     * 会原地改写原消息节点，估算把改动前后的差值记到编辑事件上，只追加模式则记在新增节点上。
     * 这样每条事件估算的是它对渲染结果的增量，压缩切点落在原消息与编辑之间时前缀仍按原始内容计。
     * 只对 accept 返回的改动节点渲染和估算，保持 O(N)。压缩会话把事件一次性读进内存，切片时在内存里重放，不再查库。
     *
     * 已知边界：状态里只有 `{ chatTitle, users }`，临时投影器的 `messagePositions` 为空，
     * 因此回复/置顶切点之前旧消息的预览不会重放；这与压缩后重建投影的行为一致。
     */
    private inner class ChatEventTimeline : CompactableTimeline {
        override val key: String get() = CHAT_EVENTS_TIMELINE_KEY

        override suspend fun <T> withSnapshotBarrier(block: suspend () -> T): T =
            projectionMutex.withLock { block() }

        /** 调用方在 [withSnapshotBarrier] 内，[projectionMutex] 已持有。 */
        override suspend fun currentEntries(): List<TimelineEntry> =
            renderer.render(projector.snapshot()).nodes

        /** 调用方在 [withSnapshotBarrier] 内，[projectionMutex] 已持有。 */
        override suspend fun visibleWatermark(snapshotSeq: Long): Long =
            minOf(lastAppliedSeq, snapshotSeq - 1)

        override suspend fun prepareCompaction(
            after: TimelineCursor?,
            previousState: JsonElement?,
        ): CompactionSession {
            val stored = repository.loadAfter(chatId, after)
            val projectionState = projectionStateOf(previousState)
            return object : CompactionSession {
                override val candidates: List<TimelineSliceCandidate> =
                    estimateCandidates(stored, projectionState)

                override fun slice(upTo: TimelineCursor, skipUpTo: TimelineCursor?): PreparedTimelineSlice {
                    val result = sliceChatEvents(
                        newProjector = ::newProjector,
                        renderer = renderer,
                        stored = stored,
                        initialState = projectionState,
                        upTo = upTo,
                        skipUpTo = skipUpTo,
                        redact = blockedUsers::redact,
                    )
                    return PreparedTimelineSlice(
                        newCursor = upTo,
                        entries = result.entries,
                        state = projectionJson.encodeToJsonElement(
                            ChatProjectionState.serializer(),
                            result.state,
                        ),
                    )
                }
            }
        }

        /** 用一次临时投影逐条 accept，把每个改动节点相对该节点上次写入的 token 差记到当前事件上。 */
        private fun estimateCandidates(
            stored: List<StoredChatEvent>,
            projectionState: ChatProjectionState,
        ): List<TimelineSliceCandidate> {
            if (stored.isEmpty()) return emptyList()
            val projector = newProjector(projectionState.chatTitle, projectionState.users)
            return estimateChatEventCandidates(projector, renderer, stored, blockedUsers::redact)
        }

        /**
         * 读库重放在当前协程完成；冷启动（尚未进入运行态）直接换上，运行期只把换投影器这件事投给串行队列，
         * 避免读库和重放占住事件消费。
         */
        override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) {
            val projectionState = state?.let {
                projectionJson.decodeFromJsonElement(ChatProjectionState.serializer(), it)
            }
            val rebuilt = buildProjection(cursor, projectionState)
            val running = this@ChatSession.state
            if (running == null) {
                projectionMutex.withLock {
                    projector = rebuilt.projector
                    lastAppliedSeq = rebuilt.lastSeq
                }
                return
            }
            val done = CompletableDeferred<Unit>()
            if (running.compactionCommands.trySend(CompactionCommand(rebuilt, done)).isFailure) return
            done.await()
        }

        private fun projectionStateOf(state: JsonElement?): ChatProjectionState =
            state?.let { projectionJson.decodeFromJsonElement(ChatProjectionState.serializer(), it) }
                ?: ChatProjectionState()
    }

    //endregion

    //region 触发判定（Mention / 回复自己 / 关联频道帖）

    private suspend fun classifyTriggers(
        running: RunningState,
        message: ChatEventPayload.Message,
        snapshot: IntermediateContext,
        seq: Long,
    ): ChatTrigger.Message {
        val isReplied = isReplyingToMe(message.replyToMessageId, snapshot)
        val isMentioned = isMentioningMe(running, message)
        return ChatTrigger.Message(
            isMentioned = isMentioned,
            isReplied = isReplied,
            isAssociatedChannelPost = message.isAssociatedChannelPost,
            seq = seq,
        )
    }

    private suspend fun isReplyingToMe(
        replyToId: String?,
        snapshot: IntermediateContext,
    ): Boolean {
        if (replyToId == null) return false
        val inMemory = snapshot.nodes.firstOrNull { node ->
            node is ContextNode.Message && node.message.messageId == replyToId
        } as? ContextNode.Message
        return if (inMemory != null) {
            inMemory.message.isMyself
        } else {
            repository.isMessageFromMyself(chatId, replyToId)
        }
    }

    private fun isMentioningMe(
        running: RunningState,
        message: ChatEventPayload.Message,
    ): Boolean {
        if (!message.content.hasMention()) return false
        val self = cachedSelfUser
        if (self == null) {
            triggerSelfUserRefresh(running)
            return false
        }
        return message.content.mentionsUser(self)
    }

    private fun triggerSelfUserRefresh(running: RunningState) {
        if (cachedSelfUser != null || state !== running) return
        if (!selfUserRefreshInFlight.compareAndSet(false, true)) return
        running.scope.launch {
            try {
                cachedSelfUser = adapter.getMe()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.debug("Failed to resolve self user in background: chatId={}", chatId, error)
            } finally {
                selfUserRefreshInFlight.set(false)
            }
        }
    }

    //endregion

    companion object {
        const val DEFAULT_DRAIN_TIMEOUT_MS = 5_000L
        const val COMPACTION_PROMPT_TEMPLATE = "compaction-trailing.peb.md"
        const val OFFLINE_NOTICE = "我已离线，之后不会主动发言。被 @ 或回复时会恢复在线。"
        const val ONLINE_NOTICE = "在线状态已恢复。"
        const val COMPACT_START_NOTICE = "正在压缩上下文…"
        const val COMPACT_DONE_NOTICE = "上下文压缩完成。"
        const val COMPACT_NOTHING_NOTICE = "没有可压缩的内容。"
        const val COMPACT_FAILED_NOTICE = "上下文压缩失败，详见日志。"
        const val COMPACT_BUSY_NOTICE = "已经在压缩了，请稍候。"
    }
}

/** 聊天投影在压缩切点时刻的状态；只用于让重建后的 Projector 接上群名与改名检测。 */
@Serializable
internal data class ChatProjectionState(
    val chatTitle: String? = null,
    val users: Map<String, ContextUser> = emptyMap(),
)

internal data class SlicedChatEvents(
    val entries: List<TimelineEntry>,
    val state: ChatProjectionState,
)

/**
 * 按切点 [upTo] 切出待摘要的聊天渲染条目与切点时刻的群名/成员表。
 *
 * 传入 [skipUpTo] 时，先重放 `<= skipUpTo` 保住群名和成员表，再从这份状态起干净投影器重放 `(skipUpTo, upTo]`，
 * 只把保留段渲染给摘要模型。
 */
internal fun sliceChatEvents(
    newProjector: (String?, Map<String, ContextUser>) -> Projector,
    renderer: Renderer,
    stored: List<StoredChatEvent>,
    initialState: ChatProjectionState,
    upTo: TimelineCursor,
    skipUpTo: TimelineCursor? = null,
    redact: (ChatEvent) -> ChatEvent? = { it },
): SlicedChatEvents {
    var index = 0
    val baseState = if (skipUpTo == null) {
        initialState
    } else {
        val skippedProjector = newProjector(initialState.chatTitle, initialState.users)
        while (index < stored.size && stored[index].seq <= skipUpTo.seq) {
            val event = stored[index++]
            val redacted = redact(event.event) ?: continue
            skippedProjector.accept(redacted, event.seq)
        }
        val skipped = skippedProjector.snapshot()
        ChatProjectionState(chatTitle = skipped.chatTitle, users = skipped.users)
    }

    val keptProjector = newProjector(baseState.chatTitle, baseState.users)
    while (index < stored.size && stored[index].seq <= upTo.seq) {
        val event = stored[index++]
        val redacted = redact(event.event) ?: continue
        keptProjector.accept(redacted, event.seq)
    }
    val snapshot = keptProjector.snapshot()
    return SlicedChatEvents(
        entries = renderer.render(snapshot).nodes,
        state = ChatProjectionState(chatTitle = snapshot.chatTitle, users = snapshot.users),
    )
}

/** 逐条把聊天事件折叠进 [projector]，按每个改动节点相对上一次写入的 token 差归因到当前事件。 */
internal fun estimateChatEventCandidates(
    projector: Projector,
    renderer: Renderer,
    stored: List<StoredChatEvent>,
    redact: (ChatEvent) -> ChatEvent? = { it },
): List<TimelineSliceCandidate> {
    val nodeTokens = ArrayList<Long>()
    return stored.map { event ->
        var delta = 0L
        val effective = redact(event.event)
        if (effective != null) {
            for (write in projector.accept(effective, event.seq)) {
                while (nodeTokens.size <= write.index) nodeTokens += 0L
                val tokens = renderer.renderNode(write.node)?.let(TokenEstimator::estimateEntry) ?: 0L
                delta += tokens - nodeTokens[write.index]
                nodeTokens[write.index] = tokens
            }
        }
        TimelineSliceCandidate(
            cursor = TimelineCursor.of(event.seq),
            estimatedTokens = delta,
        )
    }
}

private fun List<ChatContent>.hasMention(): Boolean = any { node ->
    when (node) {
        is ChatContent.Mention -> true
        is ChatContent.Bold -> node.children.hasMention()
        is ChatContent.Italic -> node.children.hasMention()
        is ChatContent.Underline -> node.children.hasMention()
        is ChatContent.Strikethrough -> node.children.hasMention()
        is ChatContent.Spoiler -> node.children.hasMention()
        is ChatContent.Blockquote -> node.children.hasMention()
        is ChatContent.Link -> node.children.hasMention()
        is ChatContent.CustomEmoji -> node.children.hasMention()
        else -> false
    }
}

private fun List<ChatContent>.mentionsUser(self: ChatUser): Boolean = any { node ->
    when (node) {
        is ChatContent.Mention -> when {
            node.userId != null -> node.userId == self.id
            self.username != null -> {
                val handle = node.children.plainText().trim().removePrefix("@")
                handle.equals(self.username, ignoreCase = true)
            }

            else -> false
        }

        is ChatContent.Bold -> node.children.mentionsUser(self)
        is ChatContent.Italic -> node.children.mentionsUser(self)
        is ChatContent.Underline -> node.children.mentionsUser(self)
        is ChatContent.Strikethrough -> node.children.mentionsUser(self)
        is ChatContent.Spoiler -> node.children.mentionsUser(self)
        is ChatContent.Blockquote -> node.children.mentionsUser(self)
        is ChatContent.Link -> node.children.mentionsUser(self)
        is ChatContent.CustomEmoji -> node.children.mentionsUser(self)
        else -> false
    }
}
