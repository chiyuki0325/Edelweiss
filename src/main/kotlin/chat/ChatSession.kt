package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.BlockedUserPolicy
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.TypingAdapter
import ink.chyk.edelweiss.adapter.TypingPollAdapter
import ink.chyk.edelweiss.adapter.chatPlatform
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.compaction.CompactionOutcome
import ink.chyk.edelweiss.agent.compaction.ForcedSummaryTool
import ink.chyk.edelweiss.agent.subagent.MESSAGE_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SubagentSpec
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.StoredChatEvent
import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.chat.prompt.renderPrimarySystemPrompt
import ink.chyk.edelweiss.chat.prompt.renderPrimaryTrailingPrompt
import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.chat.timeline.ChatProjector
import ink.chyk.edelweiss.chat.timeline.ChatRenderer
import ink.chyk.edelweiss.chat.timeline.ChatTimeline
import ink.chyk.edelweiss.chat.tools.STAY_SILENT_REASON_ARGUMENT
import ink.chyk.edelweiss.chat.tools.STAY_SILENT_TOOL_NAME
import ink.chyk.edelweiss.chat.tools.sendmessage.HumanLikenessTracker
import ink.chyk.edelweiss.chat.tools.sendmessage.SEND_MESSAGE_TOOL_NAME
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.skills.scanSkills
import io.ktor.client.HttpClient
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

private const val SUBAGENT_SYSTEM_PROMPT_TEMPLATE = "subagent-system.peb.md"

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部 agent 循环。
 *
 * 聊天投影在主 agent 的历史锁中提交。会话队列只处理已提交的命令和通知。
 */
class ChatSession(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
    private val blockedUsers: BlockedUserPolicy,
    private val repository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val agentRegistry: AgentRegistry,
    renderer: ChatRenderer = ChatRenderer(nicknameOverride = chatConfig.nicknameOverride),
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
    // 把同生共死的运行期资源打成一个包，由 start/stop 原子切换，避免平铺多个可空字段造成状态撕裂。
    private class RunningState(
        val agent: Agent,
        val scheduler: ChatAgentScheduler,
        val scope: CoroutineScope,
        val eventQueue: Channel<StoredChatEvent>,
        val notices: Channel<String>,
        val compacting: AtomicBoolean,
        val consumerJob: Job,
        val typingIndicator: WorkingTypingIndicator?,
        val removeAgentEventListener: () -> Unit,
    )

    private val logger = LoggerFactory.getLogger(javaClass)
    private val lifecycleMutex = Mutex()
    private val prompts: PromptRenderer = PromptRenderer.forChat(chatConfig.promptOverrideDir)
    private val selfUserRefreshInFlight = AtomicBoolean(false)

    /** 纯内存的最近 5 条 `send_message` 拟人化软反馈追踪器，供工具 hook 记录和尾部提示词读取。 */
    val humanLikenessTracker: HumanLikenessTracker = HumanLikenessTracker(chatConfig.humanLikeness)

    private val timeline = ChatTimeline(adapter.chatId, renderer)

    @Volatile
    private var cachedSelfUser: ChatUser? = null

    @Volatile
    private var state: RunningState? = null

    val chatId: String get() = adapter.chatId
    val agentId: String get() = "chat:$chatId"
    val agent: Agent? get() = state?.agent
    val scheduler: ChatAgentScheduler? get() = state?.scheduler
    val tools: List<AgentTool> get() = state?.agent?.tools.orEmpty()
    val events: ChatEventRepository get() = repository

    internal suspend fun recentHistory(): List<ChatNode> =
        requireNotNull(agent).context.withHistoryLock { timeline.snapshot() }

    //region 生命周期

    /** 先恢复内存历史，再接收入站事件。 */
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
                    captureSystemPrompt = { agent ->
                        val stableTitle = timeline.compactedTitle.orEmpty()
                        suspend {
                            renderPrimarySystemPrompt(
                                prompts = prompts,
                                chatId = chatId,
                                chatName = stableTitle,
                                identityName = chatConfig.identityName,
                                modelName = modelName,
                                currentChannel = chatPlatform(chatId),
                                toolChoice = toolChoice?.name?.lowercase()?.replace('_', '-').orEmpty(),
                                tools = agent.tools.map { it.name },
                                scratchpad = scratchpad,
                                skillCatalog = skillCatalog,
                            )
                        }
                    },
                    restoreSources = ::restoreHistory,
                    persistState = { cutoff -> repository.saveTitle(chatId, timeline.titleAt(cutoff)) },
                    trailingPrompt = { agent -> buildTrailingPrompt(agent) },
                    externalTimelines = listOf(timeline),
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

    private suspend fun restoreHistory(cutoff: Long) {
        val history = repository.loadHistory(chatId, cutoff)
        timeline.restore(
            history.nodes.mapNotNull { blockedUsers.redact(chatId, it) },
            history.members,
            history.compactedTitle,
            history.currentTitle,
        )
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
        val notices = Channel<String>(Channel.UNLIMITED)
        lateinit var running: RunningState
        val consumerJob = scope.launch(start = CoroutineStart.LAZY) {
            for (event in eventQueue) handleEventSafely(running, event)
        }
        running = RunningState(
            agent = agent,
            scheduler = scheduler,
            scope = scope,
            eventQueue = eventQueue,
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

    //region 历史提交与通知

    /** 将平台侧的正在输入信号转发给调度器，延长防抖等待窗口；豁免列表中的用户由调度器忽略。 */
    fun onTyping(userId: String? = null) {
        if (blockedUsers.isBlocked(chatId, userId)) return
        state?.scheduler?.onTyping(userId)
    }

    /** 平台按群串行提交。OneBot 在同一事务中确认原始收件箱记录，通知在释放历史锁后入队。 */
    suspend fun accept(event: ChatEvent, onCommit: () -> Unit = {}): StoredChatEvent {
        val running = requireNotNull(state) { "Chat session stopped: $chatId" }
        val context = running.agent.context
        val stored = context.withHistoryLock {
            val (id, mutation) = repository.write {
                val id = archive(event)
                val mutation = ChatProjector(::nextSeq).project(event, timeline, context.readUpToSeq)
                apply(chatId, mutation, timeline.compactedTitle)
                onCommit()
                id to mutation
            }
            timeline.apply(mutation)
            StoredChatEvent(id, event, mutation.messageSeq)
        }
        val result = running.eventQueue.trySend(stored)
        if (result.isFailure) {
            logger.error(
                "Chat event queue {}: chatId={} eventId={} receivedAt={}; event remains in the event store",
                if (result.isClosed) "closed" else "full", chatId, stored.id, event.receivedAt,
            )
        }
        return stored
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
        // 平台已产生实时事件时在后台异步预热自身身份缓存，绝不在串行事件循环里同步等待网络 RPC。
        if (cachedSelfUser == null) {
            triggerSelfUserRefresh(running)
        }
        val payload = event.payload
        if (payload is ChatEventPayload.Message && stored.messageSeq != null) {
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
            val triggers = classifyTriggers(running, payload, stored.messageSeq)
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

    //region 触发判定（Mention / 回复自己 / 关联频道帖）

    private suspend fun classifyTriggers(
        running: RunningState,
        message: ChatEventPayload.Message,
        seq: Long,
    ): ChatTrigger.Message {
        val isReplied = isReplyingToMe(message.replyToMessageId, running.agent)
        val isMentioned = isMentioningMe(running, message)
        return ChatTrigger.Message(
            isMentioned = isMentioned,
            isReplied = isReplied,
            isAssociatedChannelPost = message.isAssociatedChannelPost,
            seq = seq,
        )
    }

    private suspend fun isReplyingToMe(replyToId: String?, owner: Agent): Boolean {
        if (replyToId == null) return false
        val local = owner.context.withHistoryLock { timeline.original(replyToId) }
        return if (local is ChatNode.Message) local.message.isMyself
        else repository.isMessageFromMyself(chatId, replyToId)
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
