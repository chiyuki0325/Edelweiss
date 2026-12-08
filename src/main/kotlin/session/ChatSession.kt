package ink.chyk.edelweiss.session

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.plainText
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentScheduler
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.CompactionCheckpoint
import ink.chyk.edelweiss.agent.CompactionParams
import ink.chyk.edelweiss.agent.ContextCompactor
import ink.chyk.edelweiss.agent.SchedulingConfig
import ink.chyk.edelweiss.agent.StepCompletion
import ink.chyk.edelweiss.config.ChatConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextNode
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.renderer.Renderer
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * 单个聊天的完整运行时会话，连接外部世界投影与内部代理循环。
 *
 * 每个聊天独占一条串行消费协程，顺序处理入站 [ChatEvent] 与压缩后的投影重建，
 * 避免事件写入和投影重建并发竞争。外部世界快照经 [Renderer] 接进常驻聊天 [Agent] 的
 * `externalTimelines`；他人入站消息和 typing 信号驱动 [AgentScheduler]，代理每次运行结束后
 * 触发 [ContextCompactor.compactIfNeeded] 并同步推进投影与 journal 双侧游标。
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
    val renderer: Renderer = Renderer(),
    val tools: List<AgentTool> = emptyList(),
    val systemPrompt: suspend () -> String = { AgentContext.DEFAULT_SYSTEM_PROMPT },
    schedulingConfig: SchedulingConfig = SchedulingConfig(),
    private val clock: Clock = Clock.System,
) : AutoCloseable {
    private data class CompactionCommand(
        val checkpoint: CompactionCheckpoint,
        val done: CompletableDeferred<Unit>,
    )

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventQueue = Channel<ChatEvent>(chatConfig.eventQueueCapacity)
    private val compactionCommands = Channel<CompactionCommand>(Channel.UNLIMITED)
    private val lifecycleLock = Any()

    // 只在压缩 rebuild 查询 SQLite 的极短窗口内暂存已入库的重叠事件计数，避免紧随其后的队列消费重复喂进投影器。
    private val overlapSkipCounts = HashMap<ChatEvent, Int>()

    @Volatile
    private var projector: Projector = newProjector()

    @Volatile
    private var cachedSelfUser: ChatUser? = null

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    private var consumerJob: Job? = null

    val chatId: String get() = adapter.chatId
    val agentId: String get() = "chat:$chatId"
    val projectionEnabled: Boolean get() = chatConfig.projectionEnabled
    val current: IntermediateContext get() = projector.snapshot()

    val agent: Agent = agentRegistry.getOrCreate(agentId) {
        AgentSpec(
            model = chatConfig.model,
            systemPrompt = systemPrompt,
            externalTimelines = listOf { renderer.render(current).nodes },
            tools = tools,
            evictable = false,
            persistJournal = true,
        )
    }

    val scheduler: AgentScheduler = AgentScheduler(
        agent = agent,
        config = schedulingConfig,
    )

    /** 启动阶段从最近一次压缩游标恢复内存投影；应在 [start] 开始消费实时事件前调用。 */
    suspend fun restore() {
        val checkpoint = compactions.load(agentId)
        rebuildProjector(checkpoint, trackOverlap = false)
    }

    /** 启动本聊天的串行事件消费协程和事后压缩监听；重复调用无副作用。 */
    fun start() {
        synchronized(lifecycleLock) {
            if (started || closed) return
            started = true
            consumerJob = scope.launch { runActorLoop() }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                agent.runCompletions.collect { completion ->
                    launch {
                        maybeCompact(completion)
                    }
                }
            }
        }
    }

    /**
     * 非阻塞投递一条已入库的入站事件到本聊天的有界队列。
     *
     * 返回 false 表示队列已满或会话已关闭；事件仍保留在数据库事件仓库中。
     */
    fun enqueue(event: ChatEvent): Boolean = eventQueue.trySend(event).isSuccess

    /** 将平台侧的正在输入信号转发给调度器，延长防抖等待窗口。 */
    fun onTyping() {
        scheduler.onTyping()
    }

    /**
     * 压缩检查点写盘后重建内存投影器，丢弃游标前的旧节点并与重启恢复路径保持一致。
     *
     * 运行期间通过串行队列与入站事件顺序执行，避免并发写入投影器。
     */
    suspend fun applyCompaction(checkpoint: CompactionCheckpoint) {
        if (!started || closed) {
            rebuildProjector(checkpoint, trackOverlap = false)
            return
        }
        val done = CompletableDeferred<Unit>()
        compactionCommands.send(CompactionCommand(checkpoint, done))
        done.await()
    }

    /** 停止接收新事件，等待队列在超时内排空后关闭协程与调度器。 */
    suspend fun stop(drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS) {
        val activeConsumer = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            eventQueue.close()
            consumerJob
        }
        try {
            if (activeConsumer != null) {
                if (withTimeoutOrNull(drainTimeoutMs) { activeConsumer.join() } == null) {
                    logger.warn("Chat session consumer did not drain within shutdown timeout: chatId={}", chatId)
                }
            }
        } finally {
            compactionCommands.close()
            scope.cancel()
            scheduler.close()
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            eventQueue.close()
            compactionCommands.close()
        }
        scope.cancel()
        scheduler.close()
    }

    private suspend fun runActorLoop() {
        while (true) {
            val keepRunning = select {
                compactionCommands.onReceiveCatching { result ->
                    val command = result.getOrNull() ?: return@onReceiveCatching false
                    handleCompactionCommand(command)
                    true
                }
                eventQueue.onReceiveCatching { result ->
                    val event = result.getOrNull() ?: return@onReceiveCatching false
                    handleEventSafely(event)
                    true
                }
            }
            if (!keepRunning) break
        }
    }

    private suspend fun handleCompactionCommand(command: CompactionCommand) {
        try {
            // 先把已在队列里排队的事件消费完，尽量缩小与数据库重放窗口的重叠范围。
            while (true) {
                val queued = eventQueue.tryReceive().getOrNull() ?: break
                handleEventSafely(queued)
            }
            rebuildProjector(command.checkpoint, trackOverlap = true)
            command.done.complete(Unit)
        } catch (error: CancellationException) {
            command.done.cancel(error)
            throw error
        } catch (error: Throwable) {
            command.done.completeExceptionally(error)
        }
    }

    private suspend fun rebuildProjector(
        checkpoint: CompactionCheckpoint?,
        trackOverlap: Boolean,
    ) {
        val beforeLoad = clock.now()
        val restored = newProjector(
            initialTitle = checkpoint?.chatTitle,
            initialUsers = checkpoint?.users.orEmpty(),
        )
        val afterEventId = checkpoint?.cutoffEventId ?: 0L
        val loaded = repository.loadAfter(chatId, afterEventId)
        overlapSkipCounts.clear()
        for (stored in loaded) {
            restored.accept(stored.event)
            if (trackOverlap && stored.event.receivedAt >= beforeLoad) {
                overlapSkipCounts.merge(stored.event, 1, Int::plus)
            }
        }
        projector = restored
    }

    private suspend fun handleEventSafely(event: ChatEvent) {
        try {
            handleEvent(event)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error(
                "Chat session update failed: chatId={} receivedAt={}; event remains in the event store",
                chatId, event.receivedAt, error,
            )
        }
    }

    private suspend fun handleEvent(event: ChatEvent) {
        if (!consumeOverlapSkip(event)) {
            projector.accept(event)
        }
        val payload = event.payload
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
                val mentionsMe = isMentioningMe(payload, current)
                scheduler.onContextUpdated(mentionsMe = mentionsMe)
            }
        }
    }

    private fun consumeOverlapSkip(event: ChatEvent): Boolean {
        val remaining = overlapSkipCounts[event] ?: return false
        if (remaining <= 1) {
            overlapSkipCounts.remove(event)
        } else {
            overlapSkipCounts[event] = remaining - 1
        }
        return true
    }

    private suspend fun maybeCompact(completion: StepCompletion) {
        val params = CompactionParams(
            agentId = agentId,
            chatId = chatId,
            chatModel = chatConfig.model,
            compactionConfig = chatConfig.compaction,
            projectionEnabled = projectionEnabled,
            renderer = renderer,
            systemPrompt = systemPrompt,
            tools = tools,
            scheduler = scheduler,
        )
        try {
            contextCompactor.compactIfNeeded(
                params = params,
                reportedInputTokens = completion.usage.inputTokens,
                currentSystem = completion.system,
                currentMessages = completion.messages,
                onCommitted = { checkpoint ->
                    applyCompaction(checkpoint)
                    agent.applyCompaction(checkpoint)
                },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error("Post-run compaction check failed: chatId={} agentId={}", chatId, agentId, error)
        }
    }

    private suspend fun isMentioningMe(
        message: ChatEventPayload.Message,
        snapshot: IntermediateContext,
    ): Boolean {
        val replyToId = message.replyToMessageId
        if (replyToId != null) {
            val repliedToMe = snapshot.nodes.any { node ->
                node is ContextNode.Message &&
                    node.message.messageId == replyToId &&
                    node.message.isMyself
            }
            if (repliedToMe) return true
        }
        if (!message.content.hasMention()) return false
        val self = resolveSelfUser() ?: return false
        return message.content.mentionsUser(self)
    }

    private suspend fun resolveSelfUser(): ChatUser? {
        cachedSelfUser?.let { return it }
        return try {
            adapter.getMe().also { cachedSelfUser = it }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.debug("Failed to resolve self user for mention check: chatId={}", chatId, error)
            null
        }
    }

    private fun newProjector(
        initialTitle: String? = null,
        initialUsers: Map<String, ContextUser> = emptyMap(),
    ): Projector = if (projectionEnabled) {
        FragileProjector(chatId, initialTitle, initialUsers)
    } else {
        AppendOnlyProjector(chatId, initialTitle, initialUsers)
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
