package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentRunContext
import ink.chyk.edelweiss.agent.ObserveDecision
import ink.chyk.edelweiss.agent.session.Session
import kotlinx.coroutines.currentCoroutineContext
import org.slf4j.LoggerFactory

/** 给本地估算误差和模型输出预留空间。 */
internal fun safeContextWindow(window: Long, percent: Int): Long =
    (window / 100 * percent + window % 100 * percent / 100).coerceAtLeast(1L)

class DestroyOnOverflowHook(private val agent: Agent) : AgentHook {
    override suspend fun afterObserve(session: Session): ObserveDecision {
        val tokens = agent.requests.snapshot(currentCoroutineContext()[AgentRunContext]?.trailingPrompt).tokens
        if (tokens <= agent.contextWindowTokens) return ObserveDecision.CONTINUE
        LoggerFactory.getLogger(javaClass).warn(
            "Closing agent after context overflow: agentId={} tokens={} limit={}",
            agent.id, tokens, agent.contextWindowTokens,
        )
        agent.requestClose()
        return ObserveDecision.STOP
    }
}
