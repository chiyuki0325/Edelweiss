package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.OutgoingMessage
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentCompactionSpec
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.ToolOutputLimiter
import ink.chyk.edelweiss.agent.CompactableTimeline
import ink.chyk.edelweiss.agent.CompactionOutcome
import ink.chyk.edelweiss.agent.CompactionSession
import ink.chyk.edelweiss.agent.ForcedSummaryTool
import ink.chyk.edelweiss.agent.PreparedTimelineSlice
import ink.chyk.edelweiss.agent.RunEndEvent
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.agent.TimelineSliceCandidate
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.ChatModeRepository
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.renderer.Renderer
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.tools.chatTools
import ink.chyk.edelweiss.tools.STAY_SILENT_REASON_ARGUMENT
import ink.chyk.edelweiss.tools.STAY_SILENT_TOOL_NAME
import ink.chyk.edelweiss.tools.sendmessage.HumanLikenessTracker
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

private const val CHAT_EVENTS_TIMELINE_KEY = "chat_events"

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部 agent 循环。
 *
 * 构造函数零副作用，所有运行期资源（[Agent]、[ChatAgentScheduler]、协程与队列）都在 [start] 完成历史恢复后
 * 统一装配，并在 [stop] 时对称回收。运行期间由单条串行消费协程顺序处理入站 [StoredChatEvent] 与压缩重建，
 * 依靠数据库自增事件 ID 游标避免重复投喂投影器。
 *
 * TODO: 主聊天系统提示词模板与真实工具（如 `send_message` / `stay_silent` / `read_image`）尚未正式设计，
 * 当前先沿用默认系统提示词和空工具列表。
 *
 * TODO：此文件等效于旧花的driver层，目前过于庞大（700行），有token了再拆
 */
class ChatSession(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
    private val repository: ChatEventRepository,
    private val modeRepository: ChatModeRepository,
    private val agentRegistry: AgentRegistry,
    val renderer: Renderer = Renderer(),
    private val workspaceRuntime: WorkspaceRuntime,
    private val outputLimiter: ToolOutputLimiter = ToolOutputLimiter(),
    private val systemOneClient: SystemOneClient? = null,
    private val webHttpClient: HttpClient,
    private val mediaCache: MediaCache,
    val systemPrompt: suspend () -> String = { AgentContext.DEFAULT_SYSTEM_PROMPT },
    private val toolChoice: ToolChoice? = null,
    private val clock: Clock = Clock.System,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : AutoCloseable {
    private data class CompactionCommand(
        val cursor: TimelineCursor?,
        val projectionState: ChatProjectionState?,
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
    )

    private data class TriggerSignals(
        val isMentioned: Boolean = false,
        val isReplied: Boolean = false,
        val isAssociatedChannelPost: Boolean = false,
    ) {
        val shouldSkipDebounce: Boolean get() = isMentioned || isReplied || isAssociatedChannelPost

        operator fun plus(other: TriggerSignals): TriggerSignals = TriggerSignals(
            isMentioned = isMentioned || other.isMentioned,
            isReplied = isReplied || other.isReplied,
            isAssociatedChannelPost = isAssociatedChannelPost || other.isAssociatedChannelPost,
        )
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val lifecycleMutex = Mutex()
    private val selfUserRefreshInFlight = AtomicBoolean(false)
    private val triggerLock = Any()
    private var pendingTriggers = TriggerSignals()
    private var activeRunTriggers = TriggerSignals()
    private var interruptedAfterStepId: Long? = null

    /** 纯内存的最近 5 条 `send_message` 拟人化软反馈追踪器，供工具 hook 记录和尾部提示词读取。 */
    val humanLikenessTracker: HumanLikenessTracker = HumanLikenessTracker(chatConfig.humanLikeness)

    // 仅在 start 恢复与单条串行消费协程中读写：已喂入当前投影器的最大数据库事件 ID。
    private var lastAppliedEventId: Long = 0L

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
     */
    suspend fun start() {
        lifecycleMutex.withLock {
            if (state != null) return
            humanLikenessTracker.clear()
            resetTriggerState()
            // 读不到模式就不注册 agent，免得留下一个没人驱动的实例
            val offline = modeRepository.load(chatId)

            // hook 要随 agent 交给 AgentSpec，agent 的运行收尾又需要 RunningState，而两者的生命周期都属于会话。
            // 收尾回调里读 state 而不是闭包捕获：会话已经 stop 时状态可能是新的 RunningState 或 null，都不能碰。
            // 首次运行最早也要等调度器和消费者协程启动，那时 state 已经赋值。
            val lifecycle = object : AgentHook {
                // 把运行开始前累积的触发信号转到 activeRunTriggers，尾部提示词据此渲染「被@/被回复」等标记。
                override fun onRunStart() {
                    synchronized(triggerLock) {
                        activeRunTriggers = pendingTriggers
                        pendingTriggers = TriggerSignals()
                    }
                }

                override fun onRunEnd(event: RunEndEvent) {
                    val running = state ?: return
                    synchronized(triggerLock) {
                        if (event.reason == RunEndReason.INTERRUPTED) {
                            // 被新消息打断：这一批触发信号还没兑现，连同新到达的信号一起留到下一次运行。
                            pendingTriggers = activeRunTriggers + pendingTriggers
                            activeRunTriggers = TriggerSignals()
                            if (running.agent.hasUnfinishedToolLoop) {
                                interruptedAfterStepId = running.agent.lastCompletedStepId
                            }
                        } else {
                            activeRunTriggers = TriggerSignals()
                            interruptedAfterStepId = null
                        }
                    }
                }
            }
            val agent = agentRegistry.getOrCreate(agentId) {
                AgentSpec(
                    model = chatConfig.model,
                    systemPrompt = { systemPrompt() },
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
                            systemOneClient = systemOneClient,
                        )
                    },
                    hooks = { listOf(lifecycle) },
                    toolOutputMaxBytes = chatConfig.tools.maxOutputBytes,
                    backgroundThreshold = chatConfig.tools.backgroundThreshold,
                    maxConcurrentToolCalls = chatConfig.tools.maxConcurrentCalls,
                    compaction = AgentCompactionSpec(
                        maxContextTokens = chatConfig.compaction.maxContextTokens,
                        workingWindowTokens = chatConfig.compaction.workingWindowTokens,
                        instructionPrompt = { PromptRenderer.render(COMPACTION_PROMPT_TEMPLATE) },
                        forcedSummaryTool = if (chatConfig.tools.staySilent.recordReason) {
                            ForcedSummaryTool(STAY_SILENT_TOOL_NAME, STAY_SILENT_REASON_ARGUMENT)
                        } else {
                            null
                        },
                    ),
                    evictable = false,
                    persistJournal = true,
                    trimStaleSteps = chatConfig.trimStaleSteps,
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
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        )
        consumerJob.start()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.backgroundTaskCompletions.collect {
                // 后台任务完成时直接绕过防抖唤醒，让模型及时看到结果并决定是否回复
                scheduler.wake()
            }
        }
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

    private fun tearDown(running: RunningState) {
        humanLikenessTracker.clear()
        resetTriggerState()
        cancelPendingCompactions(running)
        running.scope.cancel()
        running.scheduler.close()
        agentRegistry.remove(agentId)
    }

    private fun resetTriggerState() {
        synchronized(triggerLock) {
            pendingTriggers = TriggerSignals()
            activeRunTriggers = TriggerSignals()
            interruptedAfterStepId = null
        }
    }

    private fun buildTrailingPrompt(agent: Agent): String {
        val (triggers, isInterrupted) = synchronized(triggerLock) {
            val combined = activeRunTriggers + pendingTriggers
            val interrupted = interruptedAfterStepId != null &&
                agent.lastCompletedStepId == interruptedAfterStepId
            combined to interrupted
        }
        return renderPrimaryTrailingPrompt(
            now = clock.now(),
            zone = zone,
            toolChoice = toolChoice,
            isInterrupted = isInterrupted,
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
            // 先消费掉已在队列里排队的事件，避免它们留到重建后再触发不必要的重叠判断。
            while (true) {
                val queued = running.eventQueue.tryReceive().getOrNull() ?: break
                handleEventSafely(running, queued)
            }
            rebuildProjector(command.cursor, command.projectionState)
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
        applyToProjection(stored)
        // 平台已产生实时事件时在后台异步预热自身身份缓存，绝不在串行事件循环里同步等待网络 RPC。
        if (cachedSelfUser == null) {
            triggerSelfUserRefresh(running)
        }
        val payload = stored.event.payload
        if (payload is ChatEventPayload.Message) {
            if (logger.isInfoEnabled) {
                val text = payload.content.plainText()
                val preview = if (text.length > 100) text.take(100) + "..." else text
                logger.info(
                    "New chat message: chatId={} messageId={} senderId={} isMyself={} isSelfSent={} text={} length={}",
                    chatId, payload.messageId, payload.sender?.id, payload.isMyself, payload.isSelfSent,
                    Json.encodeToString(preview), text.length,
                )
            }
            if (!payload.isSelfSent && !payload.isMyself) {
                val command = payload.content.firstOrNull() as? ChatContent.Command
                if (command != null && isAddressedToMe(command) && handleCommand(running, command)) return
                val triggers = classifyTriggers(running, payload, current)
                // 离线时只有被 @ 或被回复才唤醒：先回到在线，再照常拉起这一轮
                if (running.scheduler.isOffline && (triggers.isMentioned || triggers.isReplied)) {
                    setOffline(running, offline = false)
                }
                if (triggers.shouldSkipDebounce) {
                    synchronized(triggerLock) {
                        pendingTriggers += triggers
                    }
                }
                running.scheduler.onContextUpdated(immediate = triggers.shouldSkipDebounce)
            }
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

    private fun applyToProjection(stored: StoredChatEvent) {
        if (stored.id <= lastAppliedEventId) return
        projector.accept(stored.event)
        lastAppliedEventId = stored.id
    }

    private suspend fun rebuildProjector(cursor: TimelineCursor?, projectionState: ChatProjectionState?) {
        val restored = newProjector(
            initialTitle = projectionState?.chatTitle,
            initialUsers = projectionState?.users.orEmpty(),
        )
        val loaded = repository.loadAfter(chatId, cursor)
        for (stored in loaded) {
            restored.accept(stored.event)
        }
        lastAppliedEventId = maxOf(loaded.maxOfOrNull { it.id } ?: 0L, cursor?.id ?: 0L)
        projector = restored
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
     * 和切点时刻的投影状态。候选估算依赖两种 Projector「只追加或原地替换节点」的
     * 结构不变式：逐条 accept 前后读 [Projector.nodeCount] 记下新增节点区间，全部喂完后
     * 只拍一次 snapshot，从而保持 O(N)。压缩会话把事件一次性读进内存，切片时在内存里重放，不再查库。
     *
     * 已知边界：状态里只有 `{ chatTitle, users }`，临时投影器的 `messagePositions` 为空，
     * 因此回复/置顶切点之前旧消息的预览不会重放；这与压缩后 `rebuildProjector` 的行为一致。
     */
    private inner class ChatEventTimeline : CompactableTimeline {
        override val key: String get() = CHAT_EVENTS_TIMELINE_KEY

        override suspend fun currentEntries(): List<TimedEntry> = renderer.render(current).nodes

        override suspend fun prepareCompaction(
            after: TimelineCursor?,
            previousState: JsonElement?,
        ): CompactionSession {
            val stored = repository.loadAfter(chatId, after)
            val projectionState = projectionStateOf(previousState)
            return object : CompactionSession {
                override val candidates: List<TimelineSliceCandidate> =
                    estimateCandidates(stored, projectionState)

                override fun slice(upTo: TimelineCursor): PreparedTimelineSlice {
                    val projector = newProjector(projectionState.chatTitle, projectionState.users)
                    for (event in stored) {
                        if (TimelineCursor.of(event.event.receivedAt, event.id) > upTo) break
                        projector.accept(event.event)
                    }
                    val snapshot = projector.snapshot()
                    return PreparedTimelineSlice(
                        newCursor = upTo,
                        entries = renderer.render(snapshot).nodes,
                        state = projectionJson.encodeToJsonElement(
                            ChatProjectionState.serializer(),
                            ChatProjectionState(chatTitle = snapshot.chatTitle, users = snapshot.users),
                        ),
                    )
                }
            }
        }

        /** 用一次临时投影把每条事件新增的节点区间记下来，全部喂完后只拍一次 snapshot 再逐节点估算。 */
        private fun estimateCandidates(
            stored: List<StoredChatEvent>,
            projectionState: ChatProjectionState,
        ): List<TimelineSliceCandidate> {
            if (stored.isEmpty()) return emptyList()
            val projector = newProjector(projectionState.chatTitle, projectionState.users)
            val ranges = ArrayList<IntRange>(stored.size)
            for (event in stored) {
                val start = projector.nodeCount
                projector.accept(event.event)
                ranges += start until projector.nodeCount
            }
            val nodes = projector.snapshot().nodes
            return stored.mapIndexed { index, storedEvent ->
                val tokens = ranges[index].sumOf { nodeIndex ->
                    renderer.renderNode(nodes[nodeIndex])?.let(TokenEstimator::estimateEntry) ?: 0L
                }
                TimelineSliceCandidate(
                    cursor = TimelineCursor.of(storedEvent.event.receivedAt, storedEvent.id),
                    estimatedTokens = tokens,
                )
            }
        }

        /**
         * 冷启动（尚未进入运行态）直接在当前协程重建投影；运行期投递到串行队列，
         * 先排空已入队事件再重建，避免与实时写入并发。
         */
        override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) {
            val projectionState = state?.let {
                projectionJson.decodeFromJsonElement(ChatProjectionState.serializer(), it)
            }
            val running = this@ChatSession.state
            if (running == null) {
                rebuildProjector(cursor, projectionState)
                return
            }
            val done = CompletableDeferred<Unit>()
            if (running.compactionCommands.trySend(CompactionCommand(cursor, projectionState, done)).isFailure) return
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
    ): TriggerSignals {
        val isReplied = isReplyingToMe(message.replyToMessageId, snapshot)
        val isMentioned = isMentioningMe(running, message)
        return TriggerSignals(
            isMentioned = isMentioned,
            isReplied = isReplied,
            isAssociatedChannelPost = message.isAssociatedChannelPost,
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
private data class ChatProjectionState(
    val chatTitle: String? = null,
    val users: Map<String, ContextUser> = emptyMap(),
)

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
