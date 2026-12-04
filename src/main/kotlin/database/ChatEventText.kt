package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.plainText

/** 提取消息和编辑事件的正文，供SQL搜索；样式和结构仍以payload中的内容树为准。 */
internal fun ChatEventPayload.searchableText(): String? = when (this) {
    is ChatEventPayload.Message -> content.plainText().takeIf { it.isNotEmpty() }
    is ChatEventPayload.Edit -> content.plainText().takeIf { it.isNotEmpty() }
    else -> null
}
