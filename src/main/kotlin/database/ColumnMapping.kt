package ink.chyk.edelweiss.database

import kotlin.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.serializer
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder

/** 单个 JSON 字段与数据库实体列之间的双向类型转换。 */
interface ColumnConverter<T> {
    fun fromJson(element: JsonElement): T
    fun toJson(value: T): JsonElement
}

object ColumnConverters {
    val string: ColumnConverter<String> = object : ColumnConverter<String> {
        override fun fromJson(element: JsonElement): String {
            require(element is JsonPrimitive && element.isString) {
                "Expected JSON string, got $element"
            }
            return element.content
        }

        override fun toJson(value: String): JsonElement = JsonPrimitive(value)
    }

    val long: ColumnConverter<Long> = object : ColumnConverter<Long> {
        override fun fromJson(element: JsonElement): Long {
            require(element is JsonPrimitive && !element.isString) {
                "Expected JSON integer, got $element"
            }
            return element.long
        }

        override fun toJson(value: Long): JsonElement = JsonPrimitive(value)
    }

    val int: ColumnConverter<Int> = object : ColumnConverter<Int> {
        override fun fromJson(element: JsonElement): Int {
            require(element is JsonPrimitive && !element.isString) {
                "Expected JSON integer, got $element"
            }
            return element.int
        }

        override fun toJson(value: Int): JsonElement = JsonPrimitive(value)
    }

    val boolean: ColumnConverter<Boolean> = object : ColumnConverter<Boolean> {
        override fun fromJson(element: JsonElement): Boolean {
            require(element is JsonPrimitive && !element.isString) {
                "Expected JSON boolean, got $element"
            }
            return element.boolean
        }

        override fun toJson(value: Boolean): JsonElement = JsonPrimitive(value)
    }

    val double: ColumnConverter<Double> = object : ColumnConverter<Double> {
        override fun fromJson(element: JsonElement): Double {
            require(element is JsonPrimitive && !element.isString) {
                "Expected JSON number, got $element"
            }
            return element.double
        }

        override fun toJson(value: Double): JsonElement = JsonPrimitive(value)
    }

    /** 将任意 JSON 值完整编码为 TEXT，保留 SQL NULL、JSON `null` 与 JSON 字符串 `"null"` 的区别。 */
    val jsonString: ColumnConverter<String> = object : ColumnConverter<String> {
        override fun fromJson(element: JsonElement): String =
            Json.encodeToString(JsonElement.serializer(), element)

        override fun toJson(value: String): JsonElement =
            Json.parseToJsonElement(value)
    }

    /** 将 ISO-8601 格式的 [Instant] JSON 字符串与 Unix 纳秒 `INTEGER` 互转。 */
    val instantNanos: ColumnConverter<Long> = object : ColumnConverter<Long> {
        override fun fromJson(element: JsonElement): Long =
            Instant.parse(string.fromJson(element)).toEpochNanos()

        override fun toJson(value: Long): JsonElement =
            JsonPrimitive(instantFromEpochNanos(value).toString())
    }

    val nullableString: ColumnConverter<String?> = nullable(string)
    val nullableLong: ColumnConverter<Long?> = nullable(long)
    val nullableInt: ColumnConverter<Int?> = nullable(int)
    val nullableBoolean: ColumnConverter<Boolean?> = nullable(boolean)
    val nullableDouble: ColumnConverter<Double?> = nullable(double)
    val nullableJsonString: ColumnConverter<String?> = nullable(jsonString)
    val nullableInstantNanos: ColumnConverter<Long?> = nullable(instantNanos)

    fun <T : Any> nullable(delegate: ColumnConverter<T>): ColumnConverter<T?> = object : ColumnConverter<T?> {
        override fun fromJson(element: JsonElement): T? =
            if (element is JsonNull) null else delegate.fromJson(element)

        override fun toJson(value: T?): JsonElement =
            if (value == null) JsonNull else delegate.toJson(value)
    }
}

/**
 * 复杂可序列化对象与「实体列 + `ext` JSON 差集」之间的双向列映射。
 *
 * 写入时将对象序列化为 [JsonObject]，把声明过的字段抽到实体列，剩余字段连同嵌套骨架原样存入 [extColumn]；
 * 读取时把实体列的值填回 `ext` 再反序列化还原。新增未提取的普通字段会自动进入 `ext`。
 *
 * [nullableColumns] 列出该映射拥有的全部可空实体列。每次写入前会先将它们清为 `NULL`，
 * 避免 `UPDATE` 切换分支或嵌套对象变空时残留旧值。
 */
class ColumnMapping<T>(
    private val serializer: KSerializer<T>,
    private val extColumn: Column<String>,
    nullableColumns: Collection<Column<*>> = emptyList(),
    private val map: ColumnMappingScope.() -> Unit,
) {
    private val nullableColumns: Set<Column<*>> = nullableColumns.toSet()

    init {
        for (column in this.nullableColumns) {
            require(column.columnType.nullable) {
                "Column '${column.name}' in nullableColumns is not nullable"
            }
        }
    }

    /** 将 [value] 拆分后写入 Exposed 语句，涵盖映射声明的全部实体列与 [extColumn]。 */
    fun write(value: T, statement: UpdateBuilder<*>) {
        val encoded = encode(value)
        for ((column, columnValue) in encoded) {
            @Suppress("UNCHECKED_CAST")
            statement[column as Column<Any?>] = columnValue
        }
    }

    /** 将 [value] 编码为「实体列 → 值」映射（含 [extColumn]），供仓库写入和迁移共用。 */
    fun encode(value: T): Map<Column<*>, Any?> {
        val root = MappingJson.encodeToJsonElement(serializer, value).jsonObject
        val fields = LinkedHashMap<String, JsonElement>(root)
        val result = LinkedHashMap<Column<*>, Any?>()
        for (column in nullableColumns) {
            result[column] = null
        }
        val visited = HashSet<Column<*>>()
        val scope = ColumnMappingScope(
            direction = Direction.ENCODE,
            fields = fields,
            pathPrefix = "",
            nullableColumns = nullableColumns,
            visitedColumns = visited,
            sink = { column, columnValue -> result[column] = columnValue },
            source = { error("Source is unavailable during encode") },
        )
        scope.map()
        result[extColumn] = MappingJson.encodeToString(JsonObject.serializer(), JsonObject(fields))
        return result
    }

    /** 从 Exposed [ResultRow] 拼回完整对象。 */
    fun read(row: ResultRow): T = decode(row[extColumn]) { column -> row[column] }

    /** 从原始 `ext` 与列取值回调还原对象，不依赖 Exposed 行对象。 */
    fun decode(extJson: String, getColumn: (Column<*>) -> Any?): T {
        val root = MappingJson.parseToJsonElement(extJson).jsonObject
        val fields = LinkedHashMap<String, JsonElement>(root)
        val visited = HashSet<Column<*>>()
        val scope = ColumnMappingScope(
            direction = Direction.DECODE,
            fields = fields,
            pathPrefix = "",
            nullableColumns = nullableColumns,
            visitedColumns = visited,
            sink = { _, _ -> error("Sink is unavailable during decode") },
            source = getColumn,
        )
        scope.map()
        return MappingJson.decodeFromJsonElement(serializer, JsonObject(fields))
    }

    internal enum class Direction {
        ENCODE,
        DECODE,
    }

    companion object {
        // 默认值和显式 null 必须稳定落进 JSON，差集提取和嵌套骨架保留都依赖这个约定。
        internal val MappingJson = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = true
        }
    }
}

/** 编写双向列映射时的作用域，提供 [field] 与 [child] 两个原语。 */
class ColumnMappingScope internal constructor(
    private val direction: ColumnMapping.Direction,
    private val fields: MutableMap<String, JsonElement>,
    private val pathPrefix: String,
    private val nullableColumns: Set<Column<*>>,
    private val visitedColumns: MutableSet<Column<*>>,
    private val sink: (Column<*>, Any?) -> Unit,
    private val source: (Column<*>) -> Any?,
) {
    /** 建立当前 JSON 对象的 [key] 与实体列 [column] 之间的双向映射，并返回当前字段值。 */
    fun <T> field(
        key: String,
        column: Column<T>,
        converter: ColumnConverter<T>,
    ): T {
        val path = pathPrefix + key
        check(visitedColumns.add(column)) {
            "Column '${column.name}' mapped more than once at '$path'"
        }
        return when (direction) {
            ColumnMapping.Direction.ENCODE -> {
                if (column.columnType.nullable) {
                    check(column in nullableColumns) {
                        "Nullable column '${column.name}' at '$path' must be registered in nullableColumns"
                    }
                }
                val element = fields.remove(key)
                    ?: error("Missing JSON field '$path' while encoding column '${column.name}'")
                val value = converter.fromJson(element)
                sink(column, value)
                value
            }

            ColumnMapping.Direction.DECODE -> {
                check(key !in fields) {
                    "Field '$path' conflicts between entity column '${column.name}' and ext"
                }
                @Suppress("UNCHECKED_CAST")
                val value = source(column) as T
                fields[key] = converter.toJson(value)
                value
            }
        }
    }

    fun field(key: String, column: Column<String>): String =
        field(key, column, ColumnConverters.string)

    @JvmName("nullableStringField")
    fun field(key: String, column: Column<String?>): String? =
        field(key, column, ColumnConverters.nullableString)

    fun field(key: String, column: Column<Long>): Long =
        field(key, column, ColumnConverters.long)

    @JvmName("nullableLongField")
    fun field(key: String, column: Column<Long?>): Long? =
        field(key, column, ColumnConverters.nullableLong)

    fun field(key: String, column: Column<Int>): Int =
        field(key, column, ColumnConverters.int)

    @JvmName("nullableIntField")
    fun field(key: String, column: Column<Int?>): Int? =
        field(key, column, ColumnConverters.nullableInt)

    fun field(key: String, column: Column<Boolean>): Boolean =
        field(key, column, ColumnConverters.boolean)

    @JvmName("nullableBooleanField")
    fun field(key: String, column: Column<Boolean?>): Boolean? =
        field(key, column, ColumnConverters.nullableBoolean)

    fun field(key: String, column: Column<Double>): Double =
        field(key, column, ColumnConverters.double)

    @JvmName("nullableDoubleField")
    fun field(key: String, column: Column<Double?>): Double? =
        field(key, column, ColumnConverters.nullableDouble)

    /**
     * 进入当前 JSON 对象的嵌套子对象 [key]。
     *
     * 子对象所有字段都被提取后仍保留 `{}` 骨架，与原对象为 `null` 区分开。
     */
    fun child(key: String, block: ColumnMappingScope.() -> Unit) {
        val path = pathPrefix + key
        when (direction) {
            ColumnMapping.Direction.ENCODE -> {
                val existing = fields[key]
                    ?: error("Missing nested JSON object '$path' while encoding")
                if (existing is JsonNull) return
                check(existing is JsonObject) {
                    "Expected JSON object or null at '$path', got ${existing::class.simpleName}"
                }
                val nested = LinkedHashMap<String, JsonElement>(existing)
                childScope(nested, "$path.").block()
                fields[key] = JsonObject(nested)
            }

            ColumnMapping.Direction.DECODE -> {
                val existing = fields[key]
                if (existing == null || existing is JsonNull) return
                check(existing is JsonObject) {
                    "Expected JSON object or null at '$path' in ext, got ${existing::class.simpleName}"
                }
                val nested = LinkedHashMap<String, JsonElement>(existing)
                childScope(nested, "$path.").block()
                fields[key] = JsonObject(nested)
            }
        }
    }

    private fun childScope(nested: MutableMap<String, JsonElement>, nextPrefix: String) = ColumnMappingScope(
        direction = direction,
        fields = nested,
        pathPrefix = nextPrefix,
        nullableColumns = nullableColumns,
        visitedColumns = visitedColumns,
        sink = sink,
        source = source,
    )
}

inline fun <reified T> columnMapping(
    extColumn: Column<String>,
    nullableColumns: Collection<Column<*>> = emptyList(),
    noinline map: ColumnMappingScope.() -> Unit,
): ColumnMapping<T> = ColumnMapping(
    serializer = serializer<T>(),
    extColumn = extColumn,
    nullableColumns = nullableColumns,
    map = map,
)
