package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.agent.TaskBasis
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@DslMarker
annotation class ToolSchemaDsl

/**
 * 构造工具参数的 JSON Schema 对象，按字段声明顺序产出确定的 [JsonObject]。
 *
 * 顶层始终包含 `type: "object"` 与 `properties`（即使工具无参数），满足各家 LLM 协议对函数 schema 的要求。
 */
fun objectSchema(
    description: String? = null,
    additionalProperties: Boolean? = null,
    block: ObjectSchemaBuilder.() -> Unit = {},
): JsonObject = ObjectSchemaBuilder(description, additionalProperties).apply(block).build()

internal fun ObjectSchemaBuilder.taskBasis() = string(
    name = "task_basis",
    description = "self for your own inquiries, casual conversation, or responding to a dispute about yourself. " +
        "Checking accusations against you or defending your prior words or actions is self even if told to " +
        "look it up. assigned only for a separate, specific deliverable a member explicitly requested from " +
        "you or agreed to receive from you, including follow-up on that assignment. Tasks for others and " +
        "unaccepted offers are self.",
    enum = TaskBasis.entries.map { it.wireName },
    required = true,
)

internal fun workToolSchema(block: ObjectSchemaBuilder.() -> Unit): JsonObject = objectSchema {
    string("original_motivation", "The overall purpose that originally motivated this work.", required = true)
    taskBasis()
    string("intention", "The immediate purpose of this tool call.", required = true)
    block()
}

@ToolSchemaDsl
class ObjectSchemaBuilder internal constructor(
    private val description: String? = null,
    private val additionalProperties: Boolean? = null,
) {
    private val properties = LinkedHashMap<String, JsonObject>()
    private val required = ArrayList<String>()

    fun string(
        name: String,
        description: String? = null,
        required: Boolean = false,
        enum: List<String>? = null,
        minLength: Int? = null,
        maxLength: Int? = null,
    ) {
        property(
            name = name,
            schema = stringSchema(description, enum, minLength, maxLength),
            required = required,
        )
    }

    fun integer(
        name: String,
        description: String? = null,
        required: Boolean = false,
        minimum: Long? = null,
        maximum: Long? = null,
    ) {
        property(
            name = name,
            schema = integerSchema(description, minimum, maximum),
            required = required,
        )
    }

    fun number(
        name: String,
        description: String? = null,
        required: Boolean = false,
        minimum: Double? = null,
        maximum: Double? = null,
    ) {
        property(
            name = name,
            schema = numberSchema(description, minimum, maximum),
            required = required,
        )
    }

    fun boolean(
        name: String,
        description: String? = null,
        required: Boolean = false,
    ) {
        property(
            name = name,
            schema = booleanSchema(description),
            required = required,
        )
    }

    fun array(
        name: String,
        description: String? = null,
        required: Boolean = false,
        minItems: Int? = null,
        maxItems: Int? = null,
        block: ArraySchemaBuilder.() -> Unit,
    ) {
        property(
            name = name,
            schema = ArraySchemaBuilder(description, minItems, maxItems).apply(block).build(),
            required = required,
        )
    }

    fun obj(
        name: String,
        description: String? = null,
        required: Boolean = false,
        additionalProperties: Boolean? = null,
        block: ObjectSchemaBuilder.() -> Unit = {},
    ) {
        property(
            name = name,
            schema = ObjectSchemaBuilder(description, additionalProperties).apply(block).build(),
            required = required,
        )
    }

    /** 声明无固定类型约束的字段（如结构不固定的可选载荷）。 */
    fun any(
        name: String,
        description: String? = null,
        required: Boolean = false,
    ) {
        val schema = buildJsonObject {
            if (description != null) put("description", description)
        }
        property(name = name, schema = schema, required = required)
    }

    /** 逃生口：直接挂载手写 [JsonObject] schema。 */
    fun property(
        name: String,
        schema: JsonObject,
        required: Boolean = false,
    ) {
        require(name.isNotBlank()) { "Schema property name must not be blank" }
        require(name !in properties) { "Duplicate schema property: $name" }
        properties[name] = schema
        if (required) {
            this.required += name
        }
    }

    internal fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        if (description != null) put("description", description)
        put(
            "properties",
            buildJsonObject {
                for ((name, schema) in properties) {
                    put(name, schema)
                }
            },
        )
        if (required.isNotEmpty()) {
            put(
                "required",
                buildJsonArray {
                    for (name in required) {
                        add(JsonPrimitive(name))
                    }
                },
            )
        }
        if (additionalProperties != null) {
            put("additionalProperties", additionalProperties)
        }
    }
}

@ToolSchemaDsl
class ArraySchemaBuilder internal constructor(
    private val description: String? = null,
    private val minItems: Int? = null,
    private val maxItems: Int? = null,
) {
    private var itemSchema: JsonObject? = null

    fun items(schema: JsonObject) {
        itemSchema = schema
    }

    fun stringItems(
        description: String? = null,
        enum: List<String>? = null,
        minLength: Int? = null,
        maxLength: Int? = null,
    ) {
        items(stringSchema(description, enum, minLength, maxLength))
    }

    fun integerItems(
        description: String? = null,
        minimum: Long? = null,
        maximum: Long? = null,
    ) {
        items(integerSchema(description, minimum, maximum))
    }

    fun numberItems(
        description: String? = null,
        minimum: Double? = null,
        maximum: Double? = null,
    ) {
        items(numberSchema(description, minimum, maximum))
    }

    fun booleanItems(description: String? = null) {
        items(booleanSchema(description))
    }

    fun objectItems(
        description: String? = null,
        additionalProperties: Boolean? = null,
        block: ObjectSchemaBuilder.() -> Unit = {},
    ) {
        items(ObjectSchemaBuilder(description, additionalProperties).apply(block).build())
    }

    internal fun build(): JsonObject {
        val resolvedItems = requireNotNull(itemSchema) { "Array schema requires items definition" }
        if (minItems != null) require(minItems >= 0) { "minItems must be non-negative" }
        if (maxItems != null) require(maxItems >= 0) { "maxItems must be non-negative" }
        if (minItems != null && maxItems != null) {
            require(minItems <= maxItems) { "minItems ($minItems) must not exceed maxItems ($maxItems)" }
        }
        return buildJsonObject {
            put("type", "array")
            if (description != null) put("description", description)
            put("items", resolvedItems)
            if (minItems != null) put("minItems", minItems)
            if (maxItems != null) put("maxItems", maxItems)
        }
    }
}

private fun stringSchema(
    description: String?,
    enum: List<String>?,
    minLength: Int?,
    maxLength: Int?,
): JsonObject {
    if (enum != null) require(enum.isNotEmpty()) { "String enum must not be empty" }
    if (minLength != null) require(minLength >= 0) { "minLength must be non-negative" }
    if (maxLength != null) require(maxLength >= 0) { "maxLength must be non-negative" }
    if (minLength != null && maxLength != null) {
        require(minLength <= maxLength) { "minLength ($minLength) must not exceed maxLength ($maxLength)" }
    }
    return buildJsonObject {
        put("type", "string")
        if (description != null) put("description", description)
        if (enum != null) {
            put(
                "enum",
                buildJsonArray {
                    for (value in enum) {
                        add(JsonPrimitive(value))
                    }
                },
            )
        }
        if (minLength != null) put("minLength", minLength)
        if (maxLength != null) put("maxLength", maxLength)
    }
}

private fun integerSchema(
    description: String?,
    minimum: Long?,
    maximum: Long?,
): JsonObject {
    if (minimum != null && maximum != null) {
        require(minimum <= maximum) { "minimum ($minimum) must not exceed maximum ($maximum)" }
    }
    return buildJsonObject {
        put("type", "integer")
        if (description != null) put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }
}

private fun numberSchema(
    description: String?,
    minimum: Double?,
    maximum: Double?,
): JsonObject {
    if (minimum != null && maximum != null) {
        require(minimum <= maximum) { "minimum ($minimum) must not exceed maximum ($maximum)" }
    }
    return buildJsonObject {
        put("type", "number")
        if (description != null) put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }
}

private fun booleanSchema(description: String?): JsonObject = buildJsonObject {
    put("type", "boolean")
    if (description != null) put("description", description)
}
