package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.compaction.DestroyOnOverflowHook
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.outputText
import ink.chyk.edelweiss.agent.AgentKind
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.RunEndReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 读图入口可以直接报给模型的失败，[message] 是运行时的事实，原样交给模型。 */
class ImageReadingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 新建一条视觉会话时交给 agent 的初始上下文：系统提示词与种子消息。 */
class VisionSeed(
    val systemPrompt: String,
    val messages: List<ResponseItem.Message>,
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
 * 种子、追问和模型回答依次追加到同一份内存 Session。
 *
 * 留会话是为了让后续追问接着原图和前面的问答继续；不留的就是一次性识图（动图、贴纸、表情），
 * 跑完即从注册表摘除。留着的会话会被 LRU 淘汰、超窗时由 `DestroyOnOverflowHook` 摘除，重启也会消失，
 * 这些情况下下一次追问按种子重建。
 *
 * 同一个 id 的运行按序执行：稳定 id 意味着并发请求会撞在同一条会话上，摘旧、建新、丢弃都必须互斥。
 */
class VisionAgentRunner(
    private val agentRegistry: AgentRegistry,
) {
    /** 按会话 id 分片的锁；定长，不随图片数量增长。 */
    private val locks = Array(LOCK_STRIPES) { Mutex() }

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
        agentRegistry.remove(agentId)
        val agent = create(chatId, agentId, model, seed)
        runOnce(agent, retain)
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
        val reset = existing == null || existing.isClosing
        val agent = if (existing == null || existing.isClosing) {
            if (existing != null) agentRegistry.remove(agentId)
            create(chatId, agentId, model, rebuildSeed())
        } else existing
        agent.session.append(ModelItem.of(inputMessage("user", question)))
        VisionAnswer(runOnce(agent, retain = true), historyReset = reset)
    }

    //region 会话

    private suspend fun create(
        chatId: String,
        agentId: String,
        model: String,
        seed: VisionSeed,
    ): Agent {
        val agent = agentRegistry.getOrCreate(agentId) {
            AgentSpec(
                kind = AgentKind.VISION,
                model = model,
                chatId = chatId,
                systemPrompt = { seed.systemPrompt },
                tools = { emptyList() },
                hooks = { listOf(DestroyOnOverflowHook(it)) },
                maxSteps = 1,
                evictable = true,
                persistent = false,
            )
        }
        agent.session.append(seed.messages.map(ModelItem::of))
        return agent
    }

    private suspend fun runOnce(agent: Agent, retain: Boolean): String {
        val text = try {
            val result = agent.runAndAwait()
            result.output?.outputText()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw ImageReadingException(
                    "The vision model returned no text (run ended: ${result.reason.describe()}).",
                )
        } catch (error: Throwable) {
            agent.requestClose()
            throw error
        }
        if (!retain) agent.requestClose()
        return text
    }

    private suspend fun <T> withSessionLock(agentId: String, block: suspend () -> T): T =
        locks[(agentId.hashCode() and Int.MAX_VALUE) % locks.size].withLock { block() }

    //endregion

    private companion object {
        const val LOCK_STRIPES = 256
    }
}

fun visionAgentId(chatId: String, cacheKey: String): String = "media:$chatId:$cacheKey"

private fun RunEndReason.describe(): String = when (this) {
    RunEndReason.COMPLETED -> "completed"
    RunEndReason.INTERRUPTED -> "interrupted"
    RunEndReason.MAX_STEPS -> "reached the step limit"
    RunEndReason.STOPPED -> "stopped by the context budget"
    RunEndReason.FAILED -> "failed inside the agent loop"
}
