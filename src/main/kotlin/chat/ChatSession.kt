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
import ink.chyk.edelweiss.agent.AgentKind
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.background.BackgroundTaskHeartbeatConfig
import ink.chyk.edelweiss.agent.compaction.AgentCompactionSpec
import ink.chyk.edelweiss.agent.compaction.CompactionOutcome
import ink.chyk.edelweiss.agent.compaction.ForcedSummaryTool
import ink.chyk.edelweiss.agent.subagent.MESSAGE_AGENT_TOOL_NAME
import ink.chyk.edelweiss.agent.subagent.SubagentSpec
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.chat.model.ChatContent
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.chat.model.parseCommand
import ink.chyk.edelweiss.chat.model.plainText
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.chat.persistence.ChatModeRepository
import ink.chyk.edelweiss.chat.prompt.renderPrimarySystemPrompt
import ink.chyk.edelweiss.chat.prompt.renderPrimaryTrailingPrompt
import ink.chyk.edelweiss.adapter.PlatformApiAdapter
import ink.chyk.edelweiss.chat.persistence.ArchivedChatEvent
import ink.chyk.edelweiss.chat.persistence.messageIdOrNull
import ink.chyk.edelweiss.chat.observation.ChatItemProjection
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.observation.chatSummaryPrefix
import ink.chyk.edelweiss.chat.observation.MessageSnapshot
import ink.chyk.edelweiss.chat.tools.STAY_SILENT_REASON_ARGUMENT
import ink.chyk.edelweiss.chat.tools.STAY_SILENT_TOOL_NAME
import ink.chyk.edelweiss.chat.tools.sendmessage.HumanLikenessTracker
import ink.chyk.edelweiss.chat.tools.sendmessage.SEND_MESSAGE_TOOL_NAME
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.integrations.jsbridge.JsBridgeClient
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.skills.scanSkills
import ink.chyk.edelweiss.tools.renderWorkMotivation
import io.ktor.client.HttpClient
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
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

private const val INSPECT_LABEL = "打开 Edelweiss Inspector"
private val inspectorTicket = Regex("""#inspect=[A-Za-z0-9_-]{43}""")

private const val SUBAGENT_SYSTEM_PROMPT_TEMPLATE = "subagent-system.peb.md"

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部 agent 循环。
 *
 * 聊天归档和消息索引在同一事务提交。调度队列只处理新增的外部消息。
 */
class ChatSession(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
    private val blockedUsers: BlockedUserPolicy,
    private val repository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val agentRegistry: AgentRegistry,
    private val systemOneClient: SystemOneClient? = null,
    jsBridge: JsBridgeClient? = null,
    private val webHttpClient: HttpClient,
    private val mediaCache: MediaCache,
    private val instantViewImages: TelegramInstantViewImageRepository,
    private val mediaDescriber: MediaDescriber? = null,
    private val modelName: String,
    private val toolChoice: ToolChoice? = null,
    private val mcpManager: McpClientManager,
    internal val zone: ZoneId = ZoneId.systemDefault(),
    private val inspectorLink: ((String) -> String)? = null,
    val workspaceRuntime: WorkspaceRuntime = WorkspaceRuntime(chatConfig.runtime),
) : AutoCloseable {
    // 把同生共死的运行期资源打成一个包，由 start/stop 原子切换，避免平铺多个可空字段造成状态撕裂。
    private class RunningState(
        val agent: Agent,
        val scheduler: ChatAgentScheduler,
        val scope: CoroutineScope,
        val schedulingQueue: Channel<ArchivedChatEvent>,
        val notices: Channel<OutgoingMessage>,
        val consumerJob: Job,
        val typingIndicator: WorkingTypingIndicator?,
        val removeAgentEventListener: () -> Unit,
    )

    private fun RunningState.notice(text: String, disableLinkPreview: Boolean = false) {
        notices.trySend(OutgoingMessage(text, disableLinkPreview = disableLinkPreview))
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val lifecycleMutex = Mutex()
    private val prompts: PromptRenderer = PromptRenderer.forChat(chatConfig.promptOverrideDir)
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(workspaceRuntime)
    private val selfUserRefreshInFlight = AtomicBoolean(false)

    /** 纯内存的最近 5 条 `send_message` 拟人化软反馈追踪器，发送后记录，下次观察末尾追加到 Session。 */
    val humanLikenessTracker: HumanLikenessTracker = HumanLikenessTracker(chatConfig.humanLikeness, jsBridge = jsBridge)

    @Volatile
    private var cachedSelfUser: ChatUser? = null

    @Volatile
    private var state: RunningState? = null

    @Volatile
    var title: String? = null
        private set

    internal val messageIds = MessageIdMapper(adapter.chatId, usesShortIds = adapter !is PlatformApiAdapter)

    internal suspend fun reviewMessages(replyToMessageId: String?, limit: Int): List<MessageSnapshot> =
        repository.review(chatId, replyToMessageId, limit)

    val chatId: String get() = adapter.chatId
    val agentId: String get() = "chat:$chatId"
    val agent: Agent? get() = state?.agent
    val scheduler: ChatAgentScheduler? get() = state?.scheduler
    val tools: List<AgentTool> get() = state?.agent?.tools.orEmpty()
    val events: ChatEventRepository get() = repository

    //region 生命周期

    /** 加载聊天资料后接收入站事件。 */
    suspend fun start() {
        lifecycleMutex.withLock {
            if (state != null) return
            title = repository.title(chatId)
            humanLikenessTracker.clear()
            // 读不到模式就不注册 agent，免得留下一个没人驱动的实例
            val offline = modeRepository.load(chatId)
            val skillCatalog = scanSkills(workspaceRuntime, chatConfig.skills.resolvedFolders)
            val scratchpad = workspaceRuntime.config.scratchpad.trimEnd('/').ifEmpty { "/" }
            val subagentSpec = chatConfig.subagents?.takeIf { it.enabled }?.let { config ->
                SubagentSpec(
                    renderWorkMetadata = ::renderWorkMotivation,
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

            val wake = ChatWakeSource(chatConfig.debounce, onDebounceStateChange = { waiting ->
                (adapter as? TypingPollAdapter)?.setTypingPoll(waiting)
            })
            wake.observedThrough(repository.observationCursor(agentId, chatId))
            val agent = agentRegistry.getOrCreate(agentId) {
                AgentSpec(
                    kind = AgentKind.CHAT,
                    itemRenderer = ChatRenderer,
                    trailingPrompt = { reasons, now -> renderPrimaryTrailingPrompt(prompts, reasons, now) },
                    renderWorkMetadata = ::renderChatWorkMetadata,
                    hooks = { owner ->
                        listOf(AssignedWorkHook(owner), humanLikenessTracker, StaleOutputHook(owner, wake) {
                            scheduler?.chatActive() == true
                        })
                    },
                    model = chatConfig.model,
                    chatId = chatId,
                    systemPrompt = { agent ->
                        renderPrimarySystemPrompt(
                            prompts = prompts,
                            identityName = chatConfig.identityName,
                            modelName = modelName,
                            currentChannel = chatPlatform(chatId),
                            toolChoice = toolChoice?.name?.lowercase()?.replace('_', '-').orEmpty(),
                            tools = agent.tools.map { it.name },
                            scratchpad = scratchpad,
                            skillCatalog = skillCatalog,
                        )
                    },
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
                    outputLimiter = outputLimiter,
                    backgroundThreshold = chatConfig.tools.backgroundThreshold,
                    backgroundHeartbeat = BackgroundTaskHeartbeatConfig(),
                    maxConcurrentToolCalls = chatConfig.tools.maxConcurrentCalls,
                    compaction = AgentCompactionSpec(
                        maxContextTokens = chatConfig.compaction.maxContextTokens,
                        workingWindowTokens = chatConfig.compaction.workingWindowTokens,
                        instructionPrompt = { prompts.render(COMPACTION_PROMPT_TEMPLATE) },
                        summaryPrefix = ::chatSummaryPrefix,
                        forcedSummaryTool = ForcedSummaryTool(STAY_SILENT_TOOL_NAME, STAY_SILENT_REASON_ARGUMENT),
                    ),
                    evictable = false,
                    persistent = true,
                    subagents = subagentSpec,
                )
            }
            val source = repository.observation(
                messageIds, ChatItemProjection(zone, chatConfig.nicknameOverride), wake::observedThrough,
            )
            val running = createRunningState(agent, ChatAgentScheduler(agent, wake, source))
            state = running
            if (offline) running.scheduler.goOffline()
        }
    }

    /** 停止接收新事件，等待队列在超时内排空后关闭协程、调度器并移除注册表中的 agent。 */
    suspend fun stop(drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS) {
        val running = lifecycleMutex.withLock {
            val currentState = state ?: return
            state = null
            currentState.schedulingQueue.close()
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
        running.schedulingQueue.close()
        tearDown(running)
    }

    private fun createRunningState(agent: Agent, scheduler: ChatAgentScheduler): RunningState {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val typingIndicator = (adapter as? TypingAdapter)?.let { WorkingTypingIndicator(it, scope) }
        val removeAgentEventListener = if (typingIndicator == null) {
            {}
        } else {
            agent.addEventListener { event -> handleTypingEvent(typingIndicator, event) }
        }
        val schedulingQueue = Channel<ArchivedChatEvent>(chatConfig.eventQueueCapacity)
        val notices = Channel<OutgoingMessage>(Channel.UNLIMITED)
        lateinit var running: RunningState
        val consumerJob = scope.launch(start = CoroutineStart.LAZY) {
            for (event in schedulingQueue) handleEventSafely(running, event)
        }
        running = RunningState(
            agent = agent,
            scheduler = scheduler,
            scope = scope,
            schedulingQueue = schedulingQueue,
            notices = notices,
            consumerJob = consumerJob,
            typingIndicator = typingIndicator,
            removeAgentEventListener = removeAgentEventListener,
        )
        consumerJob.start()
        scope.launch {
            // 机械回复按入队顺序逐条发送，不占用串行事件循环
            for (notice in notices) {
                try {
                    adapter.sendMessage(notice)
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
            else -> Unit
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

    //endregion

    //region 历史提交与通知

    /** 将平台侧的正在输入信号转发给调度器，延长防抖等待窗口；豁免列表中的用户由调度器忽略。 */
    suspend fun onTyping(userId: String? = null) {
        if (blockedUsers.isBlocked(chatId, userId)) return
        val running = state ?: return
        if (userId != null && repository.isBot(chatId, userId)) return
        running.scheduler.onTyping(userId)
    }

    /** 平台按群串行提交已脱敏的事件。OneBot 在同一事务中确认原始收件箱记录。 */
    suspend fun accept(event: ChatEvent, acknowledge: () -> Unit = {}) {
        val running = requireNotNull(state) { "Chat session stopped: $chatId" }
        val message = event.payload as? ChatEventPayload.Message
        val command = message?.leadingCommand()
        if (command?.name == "inspect" && isAddressedToMe(command)) {
            repository.write { acknowledge() }
            if (!message.isMyself && !message.isSelfSent && chatConfig.inspector.allows(message.sender?.id)) {
                inspectorLink?.let { running.notice("[$INSPECT_LABEL](${it(chatId)})", disableLinkPreview = true) }
            }
            return
        }
        val content = message?.content ?: (event.payload as? ChatEventPayload.Edit)?.content
        if (content != null && isInspectorNotice(content, message)) {
            repository.write { acknowledge() }
            return
        }
        val archived = repository.write {
            archive(event).also { acknowledge() }
        }
        val payload = archived.event.payload
        if (payload is ChatEventPayload.Service && payload.action is ChatServiceAction.ChatRenamed) {
            title = payload.action.newTitle
        }
        // 即使第一条入站事件是反应或编辑，也可以提前查询自身身份，供后续 @ 判定使用。
        triggerSelfUserRefresh(running)
        when (payload) {
            is ChatEventPayload.Message -> if (!archived.isNewMessage || payload.isMyself || payload.isSelfSent) return
            is ChatEventPayload.Edit -> Unit
            else -> return
        }
        val result = running.schedulingQueue.trySend(archived)
        if (result.isFailure) {
            logger.error(
                "Chat scheduling queue {}: chatId={} eventId={} messageId={} receivedAt={}; message remains in history",
                if (result.isClosed) "closed" else "full", chatId, archived.eventId, payload.messageIdOrNull(), event.receivedAt,
            )
        }
    }

    private fun isInspectorNotice(content: List<ChatContent>, message: ChatEventPayload.Message?): Boolean {
        val text = content.plainText()
        if ((message?.isSelfSent == true || message?.isMyself == true) && text.trim() == INSPECT_LABEL) return true
        if (inspectorTicket.containsMatchIn(text) || inspectorTicket.containsMatchIn(message?.replyQuoteText.orEmpty())) return true
        return content.any {
            when (it) {
                is ChatContent.Link -> inspectorTicket.containsMatchIn(it.url)
                is ChatContent.LinkPreview -> inspectorTicket.containsMatchIn(it.url)
                else -> false
            }
        }
    }

    private fun ChatEventPayload.Message.leadingCommand() = when (val first = content.firstOrNull()) {
        is ChatContent.Command -> first
        is ChatContent.Text -> parseCommand(first.text)
        else -> null
    }

    private suspend fun handleEventSafely(running: RunningState, archived: ArchivedChatEvent) {
        val event = archived.event
        val payload = event.payload
        try {
            when (payload) {
                is ChatEventPayload.Message -> handleMessage(running, archived, payload)
                is ChatEventPayload.Edit -> running.scheduler.onEdit(archived.eventId, checkNotNull(archived.messageRowId))
                else -> return
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error(
                "Chat message handling failed: chatId={} eventId={} messageId={} receivedAt={}; message remains in history",
                chatId, archived.eventId, payload.messageIdOrNull(), event.receivedAt, error,
            )
        }
    }

    private suspend fun handleMessage(
        running: RunningState,
        archived: ArchivedChatEvent,
        payload: ChatEventPayload.Message,
    ) {
        if (logger.isInfoEnabled) {
            val text = payload.content.plainText()
            val preview = if (text.length > 100) text.take(100) + "..." else text
            val sender = payload.sender
            logger.info(
                "New chat message: chatId={} eventId={} messageId={} senderId={} senderName={} senderUsername={} senderIsBot={} text={} length={}",
                chatId, archived.eventId, payload.messageId, sender?.id, sender?.displayName, sender?.username, sender?.isBot,
                Json.encodeToString(preview), text.length,
            )
        }
        val command = payload.leadingCommand()
        if (command != null) {
            if (!isAddressedToMe(command)) {
                logger.info(
                    "Ignoring command addressed to another bot: chatId={} messageId={} command=/{} target={}",
                    chatId, payload.messageId, command.name, command.target,
                )
                if (command.name == "compact") return
            } else if (handleCommand(running, command)) {
                return
            }
        }
        val triggers = classifyTriggers(running, archived.eventId, payload)
        logger.info(
            "Chat message triggers: chatId={} messageId={} mentioned={} replied={} associatedChannelPost={} offline={}",
            chatId, payload.messageId, triggers.isMentioned, triggers.isReplied,
            triggers.isAssociatedChannelPost, running.scheduler.isOffline,
        )
        if (!running.scheduler.onMessage(triggers, archived.messageRowId)) return
        // 离线期间先登记通知，恢复在线后才允许调度。
        if (running.scheduler.isOffline && (triggers.isMentioned || triggers.isReplied)) {
            setOffline(running, offline = false)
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
                    running.notice(OFFLINE_NOTICE)
                }
                true
            }

            "online" -> {
                if (running.scheduler.isOffline) {
                    setOffline(running, offline = false)
                    running.notice(ONLINE_NOTICE)
                }
                true
            }

            "compact" -> {
                if (!running.scheduler.isOffline) running.scope.launch {
                    val notice = try {
                        when (running.agent.compact { running.notice(COMPACT_START_NOTICE) }) {
                            CompactionOutcome.COMPACTED -> COMPACT_DONE_NOTICE
                            CompactionOutcome.NOTHING_TO_COMPACT -> COMPACT_NOTHING_NOTICE
                            CompactionOutcome.BUSY -> COMPACT_BUSY_NOTICE
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logger.warn("Manual compaction failed: chatId={}", chatId, error)
                        COMPACT_FAILED_NOTICE
                    }
                    running.notice(notice)
                }
                true
            }

            else -> false
        }
    }

    private suspend fun setOffline(running: RunningState, offline: Boolean) {
        // 写库期间防抖也可能到期，离线先阻断，恢复在线则等写入成功。
        if (offline) running.scheduler.goOffline()
        try {
            modeRepository.save(chatId, offline)
        } catch (error: Exception) {
            if (offline) running.scheduler.goOnline()
            throw error
        }
        if (!offline) running.scheduler.goOnline()
    }

    //endregion

    //region 触发判定（Mention / 回复自己 / 关联频道帖）

    private suspend fun classifyTriggers(
        running: RunningState,
        eventId: Long,
        message: ChatEventPayload.Message,
    ): ChatTrigger.Message {
        val replyTargetIsSelf = isReplyingToMe(message.replyToMessageId)
        val isMentioned = isMentioningMe(running, message)
        return ChatTrigger.Message(
            isMentioned = isMentioned,
            isReplied = replyTargetIsSelf == true,
            isReplyToOther = replyTargetIsSelf == false,
            isAssociatedChannelPost = message.isAssociatedChannelPost,
            eventId = eventId,
        )
    }

    private suspend fun isReplyingToMe(replyToId: String?): Boolean? {
        if (replyToId == null) return null
        return repository.isMessageFromMyself(chatId, replyToId)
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
