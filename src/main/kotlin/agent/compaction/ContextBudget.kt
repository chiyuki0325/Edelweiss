package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.ObserveDecision
import ink.chyk.edelweiss.agent.session.Session
import org.slf4j.LoggerFactory

/** 压缩与主请求都留出 20% 给本地估算误差和模型输出。 */
internal fun safeContextWindow(contextWindowTokens: Long): Long =
    (contextWindowTokens * 0.8).toLong().coerceAtLeast(1L)

class DestroyOnOverflowHook(private val agent: Agent) : AgentHook {
    override suspend fun afterObserve(session: Session): ObserveDecision {
        val tokens = agent.requests.snapshot().tokens
        if (tokens <= agent.contextWindowTokens) return ObserveDecision.CONTINUE
        LoggerFactory.getLogger(javaClass).warn(
            "Closing agent after context overflow: agentId={} tokens={} limit={}",
            agent.id, tokens, agent.contextWindowTokens,
        )
        agent.requestClose()
        return ObserveDecision.STOP
    }
}
