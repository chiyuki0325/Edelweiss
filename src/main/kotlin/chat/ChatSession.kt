package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentCompactionSpec
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.CompactableTimeline
import ink.chyk.edelweiss.agent.PreparedTimelineSlice
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.agent.TimelineSliceCandidate
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.renderer.Renderer
import ink.chyk.edelweiss.tools.sendmessage.HumanLikenessTracker
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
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
    private val agentRegistry: AgentRegistry,
    val renderer: Renderer = Renderer(),
    private val createTools: (ChatSession) -> List<AgentTool> = { emptyList() },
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
    private val runSettledListeners = CopyOnWriteArrayList<() -> Unit>()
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

    //region 生命周期

    /**
     * 注册并恢复本聊天的 [Agent]，随后启动调度器、串行事件循环与后台任务订阅。
     *
     * 恢复必须在进入运行态（`state != null`）之前同步完成：`ChatEventTimeline` 在 `state == null`
     * 时直接在当前协程重建投影，保证首批实时消息进入投影和 `@mention` / 回复判定前 `Projector` 已就绪。
     *
     * 历史恢复失败时直接抛错，不注册 [Agent] 也不启动任何后台协程；重复调用无副作用。
     */
    suspend fun start() {
        lifecycleMutex.withLock {
            if (state != null) return
            // createTools 会通过 onRunSettled 注册工具回调，必须在这之前清理本次运行态
            runSettledListeners.clear()
            humanLikenessTracker.clear()
            resetTriggerState()

            val activeTools = createTools(this)
            lateinit var agent: Agent
            agent = agentRegistry.getOrCreate(agentId) {
                AgentSpec(
                    model = chatConfig.model,
                    systemPrompt = systemPrompt,
                    trailingPrompt = { buildTrailingPrompt(agent) },
                    externalTimelines = listOf(chatEventTimeline),
                    tools = activeTools,
                    toolOutputMaxBytes = chatConfig.tools.maxOutputBytes,
                    backgroundThreshold = chatConfig.tools.backgroundThreshold,
                    compaction = AgentCompactionSpec(
                        maxContextTokens = chatConfig.compaction.maxContextTokens,
                        workingWindowTokens = chatConfig.compaction.workingWindowTokens,
                        model = chatConfig.compaction.model,
                        instructionPrompt = { PromptRenderer.render(COMPACTION_PROMPT_TEMPLATE) },
                    ),
                    evictable = false,
                    persistJournal = true,
                )
            }
            try {
                // 此时 this.state 仍为 null，ChatEventTimeline 会在当前协程同步重建 Projector
                agent.restore()
            } catch (error: Throwable) {
                agentRegistry.remove(agentId)
                throw error
            }
            state = createRunningState(agent)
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
            if (withTimeoutOrNull(drainTimeoutMs) { running.consumerJob.join() } == null) {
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
            onRunStarted = {
                synchronized(triggerLock) {
                    activeRunTriggers = pendingTriggers
                    pendingTriggers = TriggerSignals()
                }
            },
            onRunInterrupted = {
                synchronized(triggerLock) {
                    pendingTriggers = activeRunTriggers + pendingTriggers
                    activeRunTriggers = TriggerSignals()
                    if (agent.hasUnfinishedToolLoop) {
                        interruptedAfterStepId = agent.lastCompletedStepId
                    }
                }
            },
            onRunSettled = { interrupted ->
                synchronized(triggerLock) {
                    if (!interrupted) {
                        activeRunTriggers = TriggerSignals()
                        interruptedAfterStepId = null
                    }
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val eventQueue = Channel<StoredChatEvent>(chatConfig.eventQueueCapacity)
        val compactionCommands = Channel<CompactionCommand>(Channel.UNLIMITED)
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
            consumerJob = consumerJob,
        )
        consumerJob.start()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.backgroundTaskCompletions.collect {
                // 后台任务完成时直接绕过防抖唤醒，让模型及时看到结果并决定是否回复
                scheduler.wake()
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var wasRunning = false
            agent.state.collect { currentState ->
                if (currentState > AgentState.IDLE) {
                    wasRunning = true
                } else if (wasRunning) {
                    wasRunning = false
                    for (listener in runSettledListeners) {
                        runCatching(listener).onFailure { error ->
                            logger.warn("Run-settled listener failed: chatId={}", chatId, error)
                        }
                    }
                }
            }
        }
        return running
    }

    private fun tearDown(running: RunningState) {
        running.agent.overflow?.let { reason ->
            logger.warn("Chat agent stopped on context overflow: chatId={} agentId={} reason={}", chatId, agentId, reason)
        }
        runSettledListeners.clear()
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

    /** 注册本会话 agent 每次运行结束回到 IDLE 时的回调（供工具重置单次运行态标记）。 */
    fun onRunSettled(listener: () -> Unit) {
        runSettledListeners += listener
    }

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
                val triggers = classifyTriggers(running, payload, current)
                if (triggers.shouldSkipDebounce) {
                    synchronized(triggerLock) {
                        pendingTriggers += triggers
                    }
                }
                running.scheduler.onContextUpdated(immediate = triggers.shouldSkipDebounce)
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
     * 只拍一次 snapshot，从而保持 O(N)。
     *
     * 已知边界：状态里只有 `{ chatTitle, users }`，临时投影器的 `messagePositions` 为空，
     * 因此回复/置顶切点之前旧消息的预览不会重放；这与压缩后 `rebuildProjector` 的行为一致。
     */
    private inner class ChatEventTimeline : CompactableTimeline {
        override val key: String get() = CHAT_EVENTS_TIMELINE_KEY

        override suspend fun currentEntries(): List<TimedEntry> = renderer.render(current).nodes

        override suspend fun listCandidates(
            after: TimelineCursor?,
            previousState: JsonElement?,
        ): List<TimelineSliceCandidate> {
            val stored = repository.loadAfter(chatId, after)
            if (stored.isEmpty()) return emptyList()
            val projectionState = projectionStateOf(previousState)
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

        override suspend fun prepareSlice(
            after: TimelineCursor?,
            upTo: TimelineCursor,
            previousState: JsonElement?,
        ): PreparedTimelineSlice {
            val projectionState = projectionStateOf(previousState)
            val projector = newProjector(projectionState.chatTitle, projectionState.users)
            for (stored in repository.loadAfter(chatId, after)) {
                if (TimelineCursor.of(stored.event.receivedAt, stored.id) > upTo) break
                projector.accept(stored.event)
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
