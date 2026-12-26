package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentContext
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.PreStepDecision
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.ValidatedToolCall
import ink.chyk.edelweiss.agent.background.BackgroundTaskRecord
import ink.chyk.edelweiss.agent.events.RuntimeEvent
import ink.chyk.edelweiss.agent.subagent.AgentMessage

internal class AssignedWorkHook(private val agent: Agent) : AgentHook {
    override fun onRunStart(reasons: List<RunTrigger>) {
        if (reasons.any { it.metadata.taskBasis == TaskBasis.ASSIGNED }) agent.tempStates[ASSIGNED_WORK] = true
    }

    override suspend fun beforeTools(calls: List<ValidatedToolCall>) {
        if (calls.any { it.metadata.taskBasis == TaskBasis.ASSIGNED }) agent.tempStates[ASSIGNED_WORK] = true
    }

    override suspend fun beforeStep(snapshot: AgentContext.Snapshot): PreStepDecision {
        if (agent.tempStates[ASSIGNED_WORK] == true) return PreStepDecision.Proceed

        // 后台结果也可能被正在运行的下一步直接读到，没有单独唤醒新一轮。
        val handled = agent.handledUpToSeq
        for (entry in snapshot.entries.asReversed()) {
            if (entry.seq <= handled) break
            val basis = when (entry) {
                is BackgroundTaskRecord -> entry.metadata.taskBasis
                is RuntimeEvent -> entry.metadata.taskBasis
                is AgentMessage -> entry.metadata.taskBasis
                else -> continue
            }
            if (basis == TaskBasis.ASSIGNED) {
                agent.tempStates[ASSIGNED_WORK] = true
                break
            }
        }
        return PreStepDecision.Proceed
    }
}
