package ink.chyk.edelweiss.adapter.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 消息正文的有序内容树。样式节点包含子节点，例如粗体链接可表示为Bold(Link(Text))。
 * 附件元数据单独存放在消息的attachments中，正文保留文本、提及和合并转发等内容。
 */
@Serializable
sealed interface ChatContent {
    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
    ) : ChatContent

    @Serializable
    @SerialName("code")
    data class Code(
        val text: String,
    ) : ChatContent

    @Serializable
    @SerialName("pre")
    data class Pre(
        val text: String,
        val language: String? = null,
    ) : ChatContent

    @Serializable
    @SerialName("bold")
    data class Bold(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("italic")
    data class Italic(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("underline")
    data class Underline(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("strikethrough")
    data class Strikethrough(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("spoiler")
    data class Spoiler(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("blockquote")
    data class Blockquote(
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("link")
    data class Link(
        val url: String,
        val children: List<ChatContent>,
    ) : ChatContent

    @Serializable
    @SerialName("link_preview")
    data class LinkPreview(
        val url: String,
        val displayUrl: String? = null,
        val siteName: String? = null,
        val title: String? = null,
        val description: String? = null,
        val kind: String? = null,
    ) : ChatContent

    @Serializable
    @SerialName("mention")
    data class Mention(
        val children: List<ChatContent>,
        val userId: String? = null, // 平台原始用户ID；仅文本提及或OneBot全体成员提及可为空
    ) : ChatContent

    @Serializable
    @SerialName("custom_emoji")
    data class CustomEmoji(
        val customEmojiId: String,
        val children: List<ChatContent>,
        val altText: String? = null,
        val altTextError: String? = null,
        val stickerSetName: String? = null,
    ) : ChatContent

    @Serializable
    @SerialName("face")
    data class Face(
        val faceId: String,
        val text: String,
    ) : ChatContent

    @Serializable
    @SerialName("forward")
    data class Forward(
        val messages: List<ChatForwardedMessage>,
    ) : ChatContent

    @Serializable
    @SerialName("rich")
    data class Rich(
        val text: String,
    ) : ChatContent
}

/** 合并转发中的一条子消息；与ChatForwardInfo描述的整条消息转发来源分开表示。 */
@Serializable
data class ChatForwardedMessage(
    val senderName: String,
    val content: List<ChatContent>,
    val senderId: String? = null,
)

internal fun List<ChatContent>.plainText(): String = joinToString("") { node ->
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
