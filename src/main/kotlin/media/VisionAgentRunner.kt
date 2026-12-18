package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.ExternalTimeline
import ink.chyk.edelweiss.agent.InMemorySequencer
import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.Sequencer
import ink.chyk.edelweiss.agent.TimelineEntry
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 读图入口可以直接报给模型的失败，[message] 是运行时的事实，原样交给模型。 */
class ImageReadingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 新建一条视觉会话时交给 agent 的初始上下文：系统提示词与种子消息。 */
class VisionSeed(
    val systemPrompt: String,
    val messages: List<LlmMessage>,
)

/** 一次追问的返回。[historyReset] 为 true 表示这条会话是刚按种子重建的，模型没见过此前的追问。 */
class VisionAnswer(
    val text: String,
    val historyReset: Boolean,
)

/**
 * 视觉 agent 的唯一运行入口：按调用方给的稳定 id 跑视觉模型，跑完决定留不留会话。
 *
 * 会话是 [AgentRegistry] 里的普通可淘汰 [Agent]：`maxSteps = 1`、无工具、不落盘、不压缩。
 * 外部时间线有两条——种子（建会话时定下）与追问（每轮追加），模型的回答由 step journal 记在对应
 * 序号上，下次追问时由 [ink.chyk.edelweiss.agent.AgentContext] 按序号归并成完整的多轮对话。
 *
 * 留会话是为了让后续追问接着原图和前面的问答继续；不留的就是一次性识图（动图、贴纸、表情），
 * 跑完即从注册表摘除。留着的会话会被 LRU 淘汰、超窗时由 `ContextBudgetHook` 摘除，重启也会消失，
 * 这些情况下下一次追问按种子重建。
 *
 * 同一个 id 的运行按序执行：稳定 id 意味着并发请求会撞在同一条会话上，摘旧、建新、丢弃都必须互斥。
 */
class VisionAgentRunner(
    private val agentRegistry: AgentRegistry,
) {
    /** 按会话 id 分片的锁；定长，不随图片数量增长。 */
    private val locks = Array(LOCK_STRIPES) { Mutex() }

    /** 每条在册会话追加的追问；会话不在册时这里也没有对应条目。 */
    private val questions = ConcurrentHashMap<String, QuestionTimeline>()

    /**
     * 新建一条干净会话跑一轮描述，返回模型给出的文字。
     *
     * 同 id 还挂着旧会话时先摘掉；[retain] 为 false 时跑完即摘。跑不出文字（模型报错、被打断、
     * 超窗被摘除）时一律不留在册，下一次调用按种子重建。
     */
    suspend fun describe(
        chatId: String,
        agentId: String,
        model: String,
        seed: VisionSeed,
        retain: Boolean,
    ): String = withSessionLock(agentId) {
        discard(agentId)
        runOnce(create(chatId, agentId, model, seed), retain)
    }

    /**
     * 接着同 id 的存活会话追问；不在册时按 [rebuildSeed] 重建并置 [VisionAnswer.historyReset]。
     * 追问的会话总是留着。
     */
    suspend fun ask(
        chatId: String,
        agentId: String,
        model: String,
        question: String,
        rebuildSeed: suspend () -> VisionSeed,
    ): VisionAnswer = withSessionLock(agentId) {
        val existing = agentRegistry.find(agentId)
        if (existing == null) {
            val seed = rebuildSeed()
            val agent = create(chatId, agentId, model, seed)
            questions.getValue(agentId).append(question)
            VisionAnswer(runOnce(agent, retain = true), historyReset = true)
        } else {
            questions.getValue(agentId).append(question)
            VisionAnswer(runOnce(existing, retain = true), historyReset = false)
        }
    }

    //region 会话

    private suspend fun create(chatId: String, agentId: String, model: String, seed: VisionSeed): Agent {
        val memorySequencer = InMemorySequencer()
        val seedEntry = StaticEntry(memorySequencer.next(), seed.messages)
        val timeline = QuestionTimeline(memorySequencer)
        val agent = agentRegistry.getOrCreate(agentId) {
            AgentSpec(
                model = model,
                chatId = chatId,
                systemPrompt = { seed.systemPrompt },
                externalTimelines = listOf(
                    // 种子的时刻在创建会话时定下，不能每次读时间线都取新的 now()。
                    ExternalTimeline { listOf(seedEntry) },
                    timeline,
                ),
                tools = { emptyList() },
                maxSteps = 1,
                evictable = true,
                persistJournal = false,
                memorySequencer = memorySequencer,
            )
        }
        questions[agentId] = timeline
        return agent
    }

    private suspend fun runOnce(agent: Agent, retain: Boolean): String {
        val text = try {
            val result = agent.runAndAwait()
            result.assistant?.content
                ?.filterIsInstance<LlmOutputContent.Text>()
                ?.joinToString("") { it.text }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw ImageReadingException(
                    "The vision model returned no text (run ended: ${result.reason.describe()}).",
                )
        } catch (error: Throwable) {
            discard(agent.id)
            throw error
        }
        // 超窗时 ContextBudgetHook 已经把这条会话摘出注册表，追问历史也随之作废。
        if (!retain || agentRegistry.find(agent.id) !== agent) discard(agent.id)
        return text
    }

    /** 摘掉这条会话，追问时间线一并作废。 */
    private fun discard(agentId: String) {
        agentRegistry.remove(agentId)
        questions.remove(agentId)
    }

    private suspend fun <T> withSessionLock(agentId: String, block: suspend () -> T): T =
        locks[(agentId.hashCode() and Int.MAX_VALUE) % locks.size].withLock { block() }

    /** 一条会话的追问时间线；首条种子独立于它，写在 [create] 的另一个时间线里。 */
    private class QuestionTimeline(private val sequencer: Sequencer) : ExternalTimeline {
        private val entries = ArrayList<TimelineEntry>()

        suspend fun append(question: String) {
            val entry = StaticEntry(
                seq = sequencer.next(),
                messages = listOf(LlmMessage.User(listOf(LlmInputContent.Text(question)))),
            )
            synchronized(this) { entries += entry }
        }

        override suspend fun currentEntries(): List<TimelineEntry> = synchronized(this) { entries.toList() }
    }

    //endregion

    private companion object {
        const val LOCK_STRIPES = 256
    }
}

/** 压成定长消息的时间线条目：读图会话的首条种子与每轮追问都用它。 */
private class StaticEntry(
    override val seq: Long,
    private val messages: List<LlmMessage>,
) : TimelineEntry {
    override fun toMessages(): List<LlmMessage> = messages
}

/** 视觉会话的 agent id：按 chat 隔离，chat 内按描述缓存键（即内容）归一。 */
fun visionAgentId(chatId: String, cacheKey: String): String = "media:$chatId:$cacheKey"

private fun RunEndReason.describe(): String = when (this) {
    RunEndReason.COMPLETED -> "completed"
    RunEndReason.INTERRUPTED -> "interrupted"
    RunEndReason.MAX_STEPS -> "reached the step limit"
    RunEndReason.STOPPED -> "stopped by the context budget"
    RunEndReason.FAILED -> "failed inside the agent loop"
}
