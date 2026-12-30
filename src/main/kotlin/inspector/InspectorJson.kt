package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.agent.AgentRequest
import ink.chyk.edelweiss.chat.ChatAgentScheduler
import kotlinx.serialization.json.*

internal val inspectorJson = Json { encodeDefaults = true }

internal inline fun <reified T> json(value: T): JsonElement = inspectorJson.encodeToJsonElement(value)

internal fun AgentRequest.toJson() = buildJsonObject {
    put("attempt", attempt)
    put("seq", snapshot.seq)
    put("rendered", json(call))
}

internal fun ChatAgentScheduler.ChatSnapshot.toJson() = buildJsonObject {
    put("holds", json(scheduler.holds))
    put("runInFlight", scheduler.runInFlight)
    put("pending", JsonArray(scheduler.pending.map { it.toTriggerJson() }))
    put("active", JsonArray(scheduler.active.map { it.toTriggerJson() }))
    put("carriedOver", JsonArray(scheduler.carriedOver.map { it.toTriggerJson() }))
    put("debounceWaiting", debounceWaiting)
    put("debounceWindow", json(debounceWindow))
    put("runTriggers", JsonArray(runTriggers.map { it.toTriggerJson() }))
    put("batchDeadlineMs", batchDeadlineMs)
    put("pendingDebounceSeq", pendingDebounceSeq)
    put("interruptedAfterStep", interruptedAfterStep)
}
