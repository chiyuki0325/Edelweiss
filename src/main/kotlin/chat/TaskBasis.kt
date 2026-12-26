package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ObjectSchemaBuilder
import ink.chyk.edelweiss.agent.tool.ToolPreparation
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.tools.renderWorkMotivation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal enum class TaskBasis(val wireName: String) {
    ASSIGNED("assigned"),
    SELF("self"),
    ;

    companion object {
        fun parse(value: String?): TaskBasis? = entries.firstOrNull { it.wireName == value }
    }
}

internal const val ASSIGNED_WORK = "assigned_work"

private fun ObjectSchemaBuilder.taskBasis() = string(
    name = "task_basis",
    description = "self for your own inquiries, casual conversation, or responding to a dispute about yourself. " +
        "Checking accusations against you or defending your prior words or actions is self even if told to " +
        "look it up. assigned only for a separate, specific deliverable a member explicitly requested from " +
        "you or agreed to receive from you, including follow-up on that assignment. Tasks for others and " +
        "unaccepted offers are self.",
    enum = TaskBasis.entries.map { it.wireName },
    required = true,
)

internal val JsonObject.taskBasis: TaskBasis?
    get() = TaskBasis.parse((this["task_basis"] as? JsonPrimitive)?.takeIf { it.isString }?.content)

internal fun renderChatWorkMetadata(metadata: JsonObject): String = buildString {
    metadata.taskBasis?.let { append("<task-basis>${it.wireName}</task-basis>\n") }
    append(renderWorkMotivation(metadata))
}

internal class ChatWorkTool(private val delegate: AgentTool) : AgentTool by delegate {
    override val parameters: JsonObject = withTaskBasis(delegate.parameters)

    override fun prepare(arguments: JsonElement): ToolPreparation {
        val raw = arguments as? JsonObject
        val basis = raw?.taskBasis ?: return ToolPreparation.Rejected(
            listOf("Invalid task_basis: expected 'assigned' or 'self', got ${raw?.get("task_basis") ?: "missing"}"),
        )
        val prepared = delegate.prepare(JsonObject(raw - "task_basis"))
        if (prepared !is ToolPreparation.Ready) return prepared
        return prepared.copy(
            metadata = JsonObject(prepared.metadata + ("task_basis" to JsonPrimitive(basis.wireName))),
        )
    }
}

private fun withTaskBasis(schema: JsonObject): JsonObject {
    val field = objectSchema { taskBasis() }
    val properties = schema.getValue("properties").jsonObject
    require("task_basis" !in properties)
    val ordered = buildMap {
        properties["original_motivation"]?.let { put("original_motivation", it) }
        putAll(field.getValue("properties").jsonObject)
        putAll(properties)
    }
    val requiredNames = schema["required"]?.jsonArray.orEmpty().toSet() + JsonPrimitive("task_basis")
    val required = ordered.keys.map(::JsonPrimitive).filter { it in requiredNames }
    return JsonObject(schema + mapOf("properties" to JsonObject(ordered), "required" to JsonArray(required)))
}
