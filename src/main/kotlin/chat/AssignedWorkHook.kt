package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.agent.ValidatedToolCall

internal class AssignedWorkHook(private val agent: Agent) : AgentHook {
    override fun onStepStart(reasons: List<RunTrigger>) {
        if (reasons.any { it.metadata.taskBasis == TaskBasis.ASSIGNED }) agent.tempStates[ASSIGNED_WORK] = true
    }

    override suspend fun beforeTools(calls: List<ValidatedToolCall>) {
        if (calls.any { it.metadata.taskBasis == TaskBasis.ASSIGNED }) agent.tempStates[ASSIGNED_WORK] = true
    }
}
