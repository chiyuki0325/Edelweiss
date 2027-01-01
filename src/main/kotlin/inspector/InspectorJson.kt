package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentRequest
import ink.chyk.edelweiss.agent.WakeState
import ink.chyk.edelweiss.chat.ChatAgentScheduler
import kotlinx.serialization.json.*

internal val inspectorJson = Json { encodeDefaults = true }

internal inline fun <reified T> json(value: T): JsonElement = inspectorJson.encodeToJsonElement(value)

internal fun AgentRequest.toJson() = buildJsonObject {
    put("attempt", attempt)
    put("seq", seq)
    put("rendered", json(call))
}

internal fun ChatAgentScheduler.ChatSnapshot.toJson() = buildJsonObject {
    put("holds", json(scheduler.holds))
    put("runInFlight", scheduler.runTriggers.isNotEmpty())
    put("pending", JsonArray(scheduler.pending.map { it.toTriggerJson() }))
    put("debounceWaiting", debounceWindow != null)
    put("debounceWindow", json(debounceWindow))
    put("runTriggers", JsonArray(scheduler.runTriggers.map { it.toTriggerJson() }))
    put("stepTriggers", JsonArray(scheduler.stepTriggers.map { it.toTriggerJson() }))
    putJsonObject("sources") {
        for ((name, source) in scheduler.sources) putJsonObject(name) {
            when (source) {
                WakeState.Idle -> put("state", "idle")
                is WakeState.Waiting -> {
                    put("state", "waiting")
                    put("sinceMs", source.sinceMs)
                    put("untilMs", source.untilMs)
                    put("reasons", JsonArray(source.reasons.map { it.toTriggerJson() }))
                }
                is WakeState.Ready -> {
                    put("state", "ready")
                    put("reasons", JsonArray(source.reasons.map { it.toTriggerJson() }))
                }
            }
        }
    }
}
