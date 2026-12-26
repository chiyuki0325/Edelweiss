package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.DefaultToolJson
import ink.chyk.edelweiss.agent.tool.ObjectSchemaBuilder
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolPreparation
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.util.escapeXmlText
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer

internal inline fun <reified Args> workTool(
    name: String,
    description: String,
    noinline parameters: ObjectSchemaBuilder.() -> Unit,
    lane: ToolExecutionLane,
    recoveryPolicy: ToolRecoveryPolicy,
    backgroundable: Boolean = false,
    noinline defaultIntention: (Args) -> String? = { null },
    noinline validate: (Args) -> List<String> = { emptyList() },
    noinline execute: suspend (Args) -> ToolOutcome,
): AgentTool {
    val delegate = typedTool<Args>(
        name = name,
        description = description,
        parameters = objectSchema {
            string("original_motivation", "The overall purpose that originally motivated this work.", required = true)
            string("intention", "The immediate purpose of this tool call.", required = true)
            parameters()
        },
        lane = lane,
        recoveryPolicy = recoveryPolicy,
        backgroundable = backgroundable,
        validate = validate,
        execute = execute,
    )
    return WorkTool(delegate) { args ->
        defaultIntention(DefaultToolJson.decodeFromJsonElement(serializer<Args>(), args))
    }
}

internal class WorkTool(
    private val delegate: AgentTool,
    private val defaultIntention: (JsonElement) -> String?,
) : AgentTool by delegate {
    override fun prepare(arguments: JsonElement): ToolPreparation {
        if (arguments !is JsonObject) return ToolPreparation.Rejected(listOf("Expected an object"))
        val clean = JsonObject(arguments - "original_motivation" - "intention")
        val prepared = delegate.prepare(clean)
        if (prepared !is ToolPreparation.Ready) return prepared
        val intention = arguments.text("intention") ?: defaultIntention(clean)
        return prepared.copy(metadata = buildJsonObject {
            arguments.text("original_motivation")?.let { put("original_motivation", it) }
            intention?.let { put("intention", it) }
        })
    }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

internal fun renderWorkMotivation(metadata: JsonObject): String = buildString {
    metadata.text("original_motivation")?.let {
        append("<original-motivation>${escapeXmlText(it)}</original-motivation>\n")
    }
    metadata.text("intention")?.let { append("<intention>${escapeXmlText(it)}</intention>\n") }
}
