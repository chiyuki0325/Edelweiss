package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload

/** 提取消息和编辑事件的正文，供SQL搜索；样式和结构仍以payload中的内容树为准。 */
internal fun ChatEventPayload.searchableText(): String? = when (this) {
    is ChatEventPayload.Message -> content.plainText().takeIf { it.isNotEmpty() }
    is ChatEventPayload.Edit -> content.plainText().takeIf { it.isNotEmpty() }
    else -> null
}

private fun List<ChatContent>.plainText(): String = joinToString("") { node ->
    when (node) {
        is ChatContent.Text -> node.text
        is ChatContent.Code -> node.text
        is ChatContent.Pre -> node.text
        is ChatContent.Rich -> node.text
        is ChatContent.Face -> node.text
        is ChatContent.Bold -> node.children.plainText()
        is ChatContent.Italic -> node.children.plainText()
        is ChatContent.Underline -> node.children.plainText()
        is ChatContent.Strikethrough -> node.children.plainText()
        is ChatContent.Spoiler -> node.children.plainText()
        is ChatContent.Blockquote -> node.children.plainText()
        is ChatContent.Link -> node.children.plainText()
        is ChatContent.Mention -> node.children.plainText()
        is ChatContent.CustomEmoji -> node.children.plainText()
        is ChatContent.Forward -> node.messages.joinToString("\n") { it.content.plainText() }
        is ChatContent.LinkPreview -> listOfNotNull(node.title, node.description)
            .filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { node.url }
    }
}
