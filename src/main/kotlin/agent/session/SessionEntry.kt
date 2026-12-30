package ink.chyk.edelweiss.agent.session

import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.responses.ResponseItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val RESPONSE_ITEM = "response_item"
internal const val COMPACTED = "compacted"

fun interface ItemRenderer {
    fun render(item: SessionEntry.ApplicationItem): ResponseItem.Message
}

sealed interface SessionEntry {
    sealed interface Item : SessionEntry {
        val type: String
        val raw: String
    }

    class ApplicationItem(override val type: String, override val raw: String) : Item {
        init {
            require(type.isNotBlank() && type != RESPONSE_ITEM && type != COMPACTED) { "Invalid application item type: $type" }
        }
    }

    /** 一条完整的协议记录。只有业务代码访问字段时才解码，回传时保留未建模的字段。 */
    class ModelItem private constructor(
        override val raw: String,
        val sourceModel: String?,
    ) : Item {
        override val type = RESPONSE_ITEM

        fun decode(): ResponseItem = LlmJson.decodeFromString<ResponseItem>(raw)

        companion object {
            fun of(item: ResponseItem): ModelItem {
                require(item !is ResponseItem.Reasoning) { "Reasoning requires a source model. Use appendOutput." }
                return ModelItem(LlmJson.encodeToString<ResponseItem>(item), null)
            }

            internal fun fromJson(item: JsonObject, sourceModel: String? = null): ModelItem {
                val type = item["type"] as? JsonPrimitive
                require(type != null && type.isString && type.content.isNotBlank()) {
                    "Response item requires a non-empty string type"
                }
                return ModelItem(item.toString(), sourceModel)
            }

            internal fun restore(raw: String, sourceModel: String?): ModelItem = ModelItem(raw, sourceModel)
        }
    }

    /** [through] 是摘要覆盖的最后一个条目位置，摘要可在保留的尾部之后才写入。 */
    class Compaction(val through: Long, replacement: List<Item>) : SessionEntry {
        val replacement = replacement.toList()
    }
}

data class SessionRecord(val id: Long, val entry: SessionEntry)
