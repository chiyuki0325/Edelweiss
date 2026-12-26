package ink.chyk.edelweiss.agent.subagent

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentKind
import ink.chyk.edelweiss.agent.AgentLoop
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentScheduler
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.AgentState
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.RunResult
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.tool.EMPTY_METADATA
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * 一个持有者的子代理管理器。
 *
 * 持有信箱、常驻子代理的调度器和它们的生命周期；负责创建子代理、投递消息，
 * 以及持有者被关闭时级联收掉整棵子树。
 */
class SubagentManager internal constructor(
    val mailbox: AgentMailbox,
    private val holder: Agent,
    private val registry: AgentRegistry,
    private val store: AgentMailboxStore,
    private val spec: SubagentSpec,
    private val holderModel: String,
    private val holderChatId: String,
    private val holderBackgroundThreshold: Duration?,
    private val holderOutputLimiter: ToolOutputLimiter,
) : AutoCloseable {
    private class ChildRuntime(
        val childId: String,
        val agent: Agent,
        val scheduler: AgentScheduler,
        val removeCloseListener: () -> Unit,
        val removeCloseGuard: () -> Unit,
    )

    private val logger = LoggerFactory.getLogger(javaClass)
    private val closed = AtomicBoolean(false)
    private val children = ConcurrentHashMap<String, ChildRuntime>()
    private val pins = ConcurrentHashMap<String, AtomicInteger>()

    /** 是否还有子代理在跑、有后台任务、子树里有人活动，或者自己的信箱里有没读过的信。 */
    val hasActiveChildren: Boolean
        get() {
            if (closed.get()) return false
            if (mailbox.hasUnreadArrivals) return true
            for (runtime in children.values) {
                val child = runtime.agent
                if (child.state.value != AgentState.IDLE) return true
                if (child.activeBackgroundTasks.isNotEmpty()) return true
                if (child.subagents?.hasActiveChildren == true) return true
            }
            return false
        }

    /** 持有者名下的子代理 id；第一次调用时从库中读取。 */
    suspend fun childIds(): Set<String> = mailbox.childIds()

    /** 创建一个子代理并拉起第一轮，返回新子代理的 id。 */
    suspend fun spawn(
        task: String,
        context: String? = null,
        expectedOutput: String? = null,
        metadata: JsonObject = EMPTY_METADATA,
    ): String {
        require(task.isNotBlank()) { "task must not be blank" }
        checkOpen()
        val message = store.insertTask(mailbox.ownerId, renderTask(task, context, expectedOutput), metadata)
        val childId = message.to
        mailbox.addChild(childId)
        pin(childId)
        try {
            checkOpen()
            val runtime = ensureResident(childId)
            if (!isOpen()) {
                cleanup(runtime)
                error("Subagent manager is closed")
            }
            runtime.agent.emitEvent(AgentEvent.MessageArrived(message))
            runtime.scheduler.requestRun(SubagentStarted(childId))
            if (!isOpen()) {
                cleanup(runtime)
                error("Subagent manager is closed")
            }
            return childId
        } finally {
            unpin(childId)
        }
    }

    /** 给持有者的某个子代理投一条消息并拉起它；返回已经写进表里的消息。 */
    suspend fun sendMessage(childId: String, content: String): AgentMessage {
        checkOpen()
        require(childId in mailbox.childIds()) { "Unknown subagent: $childId" }
        pin(childId)
        try {
            checkOpen()
            val runtime = ensureResident(childId)
            if (!isOpen()) {
                cleanup(runtime)
                error("Subagent manager is closed")
            }
            val message = runtime.agent.receive(mailbox.ownerId, AgentMessageType.MESSAGE, content)
            if (!isOpen()) {
                cleanup(runtime)
                error("Subagent manager is closed")
            }
            runtime.scheduler.requestRun(AgentMessageArrived(message.id, message.seq))
            if (!isOpen()) {
                cleanup(runtime)
                error("Subagent manager is closed")
            }
            return message
        } finally {
            unpin(childId)
        }
    }

    private fun ensureResident(childId: String): ChildRuntime {
        children[childId]?.let { return it }
        val agent = registry.getOrCreate(childId, mailbox) { childSpec() }
        children[childId]?.let { return it }

        var runtime: ChildRuntime? = null
        val closeFired = AtomicBoolean(false)
        val removeCloseListener = agent.addCloseListener {
            closeFired.set(true)
            runtime?.let(::detach)
        }
        if (closeFired.get()) {
            removeCloseListener()
            error("Subagent $childId is already closed")
        }
        val removeCloseGuard = agent.addCloseGuard { (pins[childId]?.get() ?: 0) == 0 }
        val scheduler = AgentScheduler(agent)
        val created = ChildRuntime(childId, agent, scheduler, removeCloseListener, removeCloseGuard)
        runtime = created

        val previous = children.putIfAbsent(childId, created)
        if (previous != null) {
            created.scheduler.close()
            removeCloseListener()
            removeCloseGuard()
            return previous
        }
        if (closeFired.get() || !isOpen()) {
            cleanup(created)
            error("Subagent $childId is not available")
        }
        return created
    }

    private fun detach(runtime: ChildRuntime) {
        children.remove(runtime.childId, runtime)
        runtime.scheduler.close()
        runtime.removeCloseGuard()
    }

    private fun cleanup(runtime: ChildRuntime) {
        runtime.scheduler.close()
        registry.remove(runtime.childId)
        children.remove(runtime.childId, runtime)
    }

    private fun childSpec(): AgentSpec {
        val childSubagents = if (spec.maxDepth > 1) {
            spec.copy(maxDepth = spec.maxDepth - 1)
        } else {
            null
        }
        return AgentSpec(
            kind = AgentKind.SUBAGENT,
            model = spec.model ?: holderModel,
            chatId = holderChatId,
            systemPrompt = spec.systemPrompt,
            renderWorkMetadata = spec.renderWorkMetadata,
            trailingPrompt = { null },
            externalTimelines = emptyList(),
            compaction = spec.compaction,
            tools = spec.tools,
            maxSteps = spec.maxSteps,
            toolOutputMaxBytes = spec.toolOutputMaxBytes,
            outputLimiter = holderOutputLimiter,
            maxConcurrentToolCalls = spec.maxConcurrentToolCalls,
            backgroundThreshold = spec.backgroundThreshold ?: holderBackgroundThreshold,
            evictable = true,
            persistJournal = true,
            subagents = childSubagents,
            pool = AgentRegistry.SUBAGENT_POOL,
        )
    }

    private fun pin(childId: String) {
        pins.computeIfAbsent(childId) { AtomicInteger(0) }.incrementAndGet()
    }

    private fun unpin(childId: String) {
        pins[childId]?.decrementAndGet()
    }

    private fun isOpen(): Boolean = !closed.get() && !holder.isClosing

    private fun checkOpen() {
        check(isOpen()) { "Subagent manager is closed" }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val runtimes = children.values.toList()
        for (runtime in runtimes) {
            runtime.scheduler.close()
        }
        for (runtime in runtimes) {
            registry.remove(runtime.childId)
            children.remove(runtime.childId, runtime)
        }
    }
}

private fun renderTask(task: String, context: String?, expectedOutput: String?): String = buildString {
    append("Task: ")
    append(task.trim())
    context?.trim()?.takeIf { it.isNotEmpty() }?.let {
        append("\nContext: ")
        append(it)
    }
    expectedOutput?.trim()?.takeIf { it.isNotEmpty() }?.let {
        append("\nExpected output: ")
        append(it)
    }
}

/**
 * 带父信箱的子代理在一轮结束、回到 IDLE 之前，把结果或运行时错误交回父代理。
 *
 * 写库失败时在钩子里自己重试；钩子抛出的异常不会被 [AgentLoop] 向上传播，
 * 所以重试耗尽后只记日志。
 */
internal class SubagentResultHook(
    private val agentId: String,
    private val parentMailbox: AgentMailbox,
    private val maxSteps: Int,
) : AgentHook {
    private val logger = LoggerFactory.getLogger(javaClass)

    override suspend fun onRunEnd(result: RunResult) {
        val delivery = when (result.reason) {
            RunEndReason.COMPLETED -> {
                val assistant = result.assistant ?: return
                if (assistant.content.any { it is LlmOutputContent.ToolCall }) return
                val text = assistant.content
                    .filterIsInstance<LlmOutputContent.Text>()
                    .joinToString("") { it.text }
                if (text.isBlank()) {
                    AgentMessageType.ERROR to "Subagent completed without a final reply."
                } else {
                    AgentMessageType.RESULT to text
                }
            }

            RunEndReason.MAX_STEPS ->
                AgentMessageType.ERROR to "Reached maxSteps ($maxSteps) without completing the task."

            RunEndReason.FAILED -> {
                val error = result.error
                val className = error?.let { it::class.simpleName ?: it.javaClass.simpleName }
                val message = error?.message?.takeIf { it.isNotBlank() }
                AgentMessageType.ERROR to when {
                    error == null -> "Agent loop failed."
                    message == null -> className.orEmpty()
                    else -> "$className: $message"
                }
            }

            RunEndReason.INTERRUPTED,
            RunEndReason.STOPPED,
            -> return
        }
        deliver(delivery.first, delivery.second)
    }

    private suspend fun deliver(type: AgentMessageType, content: String) {
        var lastError: Throwable? = null
        for (attempt in 1..MAX_DELIVERY_ATTEMPTS) {
            try {
                parentMailbox.post(agentId, type, content)
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
                if (attempt < MAX_DELIVERY_ATTEMPTS) {
                    delay(DELIVERY_RETRY_DELAY * attempt)
                }
            }
        }
        logger.error(
            "Failed to deliver subagent message: agentId={} parent={} type={} content={} error={}",
            agentId,
            parentMailbox.ownerId,
            type.wireName,
            content,
            lastError?.message ?: lastError?.javaClass?.simpleName,
        )
    }

    private companion object {
        const val MAX_DELIVERY_ATTEMPTS = 3
        val DELIVERY_RETRY_DELAY = 100.milliseconds
    }
}

/** 子代理第一轮运行的触发原因。 */
data class SubagentStarted(val childId: String) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        put("seq", seq)
        put("kind", "subagentStarted")
        put("childId", childId)
    }
}

/** 子代理收到新消息的触发原因。 */
data class AgentMessageArrived(
    val messageId: Long,
    override val seq: Long? = null,
    override val metadata: JsonObject = EMPTY_METADATA,
) : RunTrigger {
    override fun toTriggerJson() = buildJsonObject {
        put("seq", seq)
        if (metadata.isNotEmpty()) put("metadata", metadata)
        put("kind", "mail")
        put("messageId", messageId)
    }
}

typealias Started = SubagentStarted
typealias MessageArrived = AgentMessageArrived
