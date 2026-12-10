package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.BackgroundTaskManager
import ink.chyk.edelweiss.agent.CompactionCheckpoint
import ink.chyk.edelweiss.agent.CompactionParams
import ink.chyk.edelweiss.agent.ContextCompactor
import ink.chyk.edelweiss.agent.StepCompletion
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector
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
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部 agent 循环。
 *
 * 构造函数零副作用，所有运行期资源（[Agent]、[ChatAgentScheduler]、协程与队列）都在 [start] 完成历史恢复后
 * 统一装配，并在 [stop] 时对称回收。运行期间由单条串行消费协程顺序处理入站 [StoredChatEvent] 与压缩重建，
 * 依靠数据库自增事件 ID 游标避免重复投喂投影器。
 *
 * TODO: 主聊天系统提示词模板与真实工具（如 `send_message` / `stay_silent` / `read_image`）尚未正式设计，
 * 当前先沿用默认系统提示词和空工具列表。
 */
class ChatSession(
    val adapter: Adapter,
    val chatConfig: ChatConfig,
    private val repository: ChatEventRepository,
    private val compactions: AgentCompactionRepository,
    private val agentRegistry: AgentRegistry,
    private val contextCompactor: ContextCompactor,
    private val backgroundTasks: BackgroundTaskManager? = null,
    val renderer: Renderer = Renderer(),
    private val createTools: (ChatSession) -> List<AgentTool> = { emptyList() },
    val systemPrompt: suspend () -> String = { AgentContext.DEFAULT_SYSTEM_PROMPT },
    private val toolChoice: ToolChoice? = null,
    private val clock: Clock = Clock.System,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : AutoCloseable {
    private data class CompactionCommand(
        val checkpoint: CompactionCheckpoint,
        val done: CompletableDeferred<Unit>,
    )

    // 把同生共死的运行期资源打成一个包，由 start/stop 原子切换，避免平铺多个可空字段造成状态撕裂。
    private class RunningState(
        val agent: Agent,
        val scheduler: ChatAgentScheduler,
        val tools: List<AgentTool>,
        val scope: CoroutineScope,
        val eventQueue: Channel<StoredChatEvent>,
        val compactionCommands: Channel<CompactionCommand>,
        val consumerJob: Job,
        val unsubscribeBackgroundTasks: () -> Unit = {},
        val compacting: AtomicBoolean = AtomicBoolean(false),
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

    // 最近一次压缩覆盖到的后台任务复合游标 (completedAt, id)，读取后台任务时间线时跳过已摘要的历史任务。
    @Volatile
    private var lastCompactedTaskCompletedAt: kotlin.time.Instant? = null

    @Volatile
    private var lastCompactedTaskId: Long = 0L

    @Volatile
    private var projector: Projector = newProjector()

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
    val tools: List<AgentTool> get() = state?.tools.orEmpty()

    // --- 生命周期 ---

    /**
     * 从最近一次压缩游标恢复内存投影，并启动本聊天的 agent、调度器、串行事件循环和事后压缩监听。
     *
     * 历史恢复失败时直接抛错，不注册 [Agent] 也不启动任何后台协程；重复调用无副作用。
     */
    suspend fun start() {
        lifecycleMutex.withLock {
            if (state != null) return
            val checkpoint = compactions.load(agentId)
            rebuildProjector(checkpoint)
            state = createRunningState()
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

    private fun createRunningState(): RunningState {
        runSettledListeners.clear()
        humanLikenessTracker.clear()
        resetTriggerState()
        val activeTools = createTools(this)
        val externalTimelines = buildList<suspend () -> List<ink.chyk.edelweiss.agent.TimedEntry>> {
            add { renderer.render(current).nodes }
            if (backgroundTasks != null) {
                add { backgroundTasks.completedTimeline(agentId, lastCompactedTaskCompletedAt, lastCompactedTaskId) }
            }
        }
        lateinit var agent: Agent
        agent = agentRegistry.getOrCreate(agentId) {
            AgentSpec(
                model = chatConfig.model,
                systemPrompt = systemPrompt,
                trailingPrompt = { buildTrailingPrompt(agent) },
                externalTimelines = externalTimelines,
                tools = activeTools,
                toolOutputMaxBytes = chatConfig.tools.maxOutputBytes,
                backgroundThreshold = if (backgroundTasks != null) chatConfig.tools.backgroundThreshold else null,
                evictable = false,
                persistJournal = true,
            )
        }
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
        val unsubscribeBg = backgroundTasks?.onTaskCompleted(agentId) {
            // 后台任务完成时直接绕过防抖唤醒，让模型及时看到结果并决定是否回复
            scheduler.wake()
        } ?: {}
        running = RunningState(
            agent = agent,
            scheduler = scheduler,
            tools = activeTools,
            scope = scope,
            eventQueue = eventQueue,
            compactionCommands = compactionCommands,
            consumerJob = consumerJob,
            unsubscribeBackgroundTasks = unsubscribeBg,
        )
        consumerJob.start()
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.runCompletions.collect { completion ->
                launch {
                    maybeCompact(running, completion)
                }
            }
        }
        return running
    }

    private fun tearDown(running: RunningState) {
        running.unsubscribeBackgroundTasks()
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
            activeBackgroundTasks = backgroundTasks?.activeTasks(agentId).orEmpty(),
        )
    }

    // --- 外部入口 ---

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

    /**
     * 压缩检查点写盘后重建内存投影器，丢弃游标前的旧节点并与重启恢复路径保持一致。
     *
     * 运行期间通过串行队列与入站事件顺序执行，避免并发写入投影器。
     */
    suspend fun applyCompaction(checkpoint: CompactionCheckpoint) {
        val running = state
        if (running == null) {
            rebuildProjector(checkpoint)
            return
        }
        val done = CompletableDeferred<Unit>()
        if (running.compactionCommands.trySend(CompactionCommand(checkpoint, done)).isFailure) {
            return
        }
        done.await()
    }

    // --- 串行消费循环 ---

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
            rebuildProjector(command.checkpoint)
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

    // --- 外部世界投影 ---

    private fun applyToProjection(stored: StoredChatEvent) {
        if (stored.id <= lastAppliedEventId) return
        projector.accept(stored.event)
        lastAppliedEventId = stored.id
    }

    private suspend fun rebuildProjector(checkpoint: CompactionCheckpoint?) {
        val restored = newProjector(
            initialTitle = checkpoint?.chatTitle,
            initialUsers = checkpoint?.users.orEmpty(),
        )
        val afterEventId = checkpoint?.cutoffEventId ?: 0L
        val loaded = repository.loadAfter(chatId, afterEventId)
        for (stored in loaded) {
            restored.accept(stored.event)
        }
        lastAppliedEventId = loaded.maxOfOrNull { it.id } ?: afterEventId
        lastCompactedTaskCompletedAt = checkpoint?.cutoffTaskCompletedAt
        lastCompactedTaskId = checkpoint?.cutoffTaskId ?: 0L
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

    // --- 触发判定（Mention / 回复自己 / 关联频道帖） ---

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

    // --- 事后上下文压缩 ---

    /** 每次 agent 运行结束后检查本次输入 token 是否超过上限；满足条件时临时阻断调度器并执行压缩，落盘后同步推进投影与 agent 游标。 */
    private suspend fun maybeCompact(
        running: RunningState,
        completion: StepCompletion,
    ) {
        if (
            !contextCompactor.shouldAutoCompact(
                agentId = agentId,
                reportedInputTokens = completion.usage.inputTokens,
                system = completion.system,
                messages = completion.messages,
                config = chatConfig.compaction,
            )
        ) {
            return
        }
        if (!running.compacting.compareAndSet(false, true)) return

        val params = CompactionParams(
            agentId = agentId,
            chatId = chatId,
            chatModel = chatConfig.model,
            compactionConfig = chatConfig.compaction,
            projectionEnabled = projectionEnabled,
            renderer = renderer,
            systemPrompt = systemPrompt,
            tools = running.tools,
        )
        running.scheduler.hold(HoldReason.COMPACTING)
        try {
            contextCompactor.compactIfNeeded(
                params = params,
                reportedInputTokens = completion.usage.inputTokens,
                currentSystem = completion.system,
                currentMessages = completion.messages,
                onCommitted = { checkpoint ->
                    applyCompaction(checkpoint)
                    running.agent.applyCompaction(checkpoint)
                },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error("Post-run compaction check failed: chatId={} agentId={}", chatId, agentId, error)
        } finally {
            running.compacting.set(false)
            running.scheduler.release(HoldReason.COMPACTING)
        }
    }

    companion object {
        const val DEFAULT_DRAIN_TIMEOUT_MS = 5_000L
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
