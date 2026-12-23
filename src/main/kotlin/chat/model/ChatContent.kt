package ink.chyk.edelweiss.chat.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 消息正文的有序内容树。样式节点包含子节点，例如粗体链接可表示为Bold(Link(Text))。
 * 附件元数据单独存放在消息的attachments中，正文保留文本、提及和合并转发等内容。
 */
@Serializable
sealed interface ChatContent {
    /** 正文顶层的媒体块，index 指向同一版本消息中的附件槽位。 */
    @Serializable
    @SerialName("attachment_ref")
    data class AttachmentRef(val index: Int) : ChatContent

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

    /**
     * 平台认出的命令写法，例如 `/offline` 或 `/offline@BotName`。
     *
     * 只有各平台适配器认得出的写法才会变成这个节点，命令后面的正文仍是普通文本。
     * 上层只把「正文第一个节点是命令」的消息当命令处理，不认识的命令按普通消息处理。
     */
    @Serializable
    @SerialName("command")
    data class Command(
        val name: String,
        val target: String? = null, // 命令指定的目标 bot 用户名，不带 @；没有指定时为 null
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
        is ChatContent.AttachmentRef -> "[Attachment]"
        is ChatContent.Text -> node.text
        is ChatContent.Code -> node.text
        is ChatContent.Pre -> node.text
        is ChatContent.Rich -> node.text
        is ChatContent.Face -> node.text
        is ChatContent.Command -> node.literal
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

/** 命令节点的原始写法；渲染和检索文本都按它原样输出。 */
internal val ChatContent.Command.literal: String
    get() = "/" + name + (target?.let { "@$it" } ?: "")

private val COMMAND_PATTERN = Regex("""^/([a-z0-9_]{1,32})(?:@([A-Za-z0-9_]{5,32}))?(?=\s|$)""")

/**
 * 从消息开头解析命令写法；不是命令写法时返回 null。
 *
 * 名字和用户名的字符范围沿用 Telegram 的规定：命令名 1–32 个小写字母、数字或下划线，
 * 用户名 5–32 个字母、数字或下划线，后面必须是空白或消息结束。
 */
internal fun parseCommand(text: String): ChatContent.Command? =
    COMMAND_PATTERN.find(text)?.let { match ->
        ChatContent.Command(match.groupValues[1], match.groupValues[2].takeIf(String::isNotEmpty))
    }
