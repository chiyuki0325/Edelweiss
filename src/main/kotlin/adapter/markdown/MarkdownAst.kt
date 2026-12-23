package ink.chyk.edelweiss.adapter.markdown

import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Nodes
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.parser.delimiter.DelimiterProcessor
import org.commonmark.parser.delimiter.DelimiterRun

/** 行内剧透节点，对应 Markdown 里的 `||内容||` 语法。 */
class Spoiler : CustomNode()

private object SpoilerDelimiterProcessor : DelimiterProcessor {
    override fun getOpeningCharacter(): Char = '|'
    override fun getClosingCharacter(): Char = '|'
    override fun getMinLength(): Int = 2

    override fun process(openingRun: DelimiterRun, closingRun: DelimiterRun): Int {
        if (openingRun.length() < 2 || closingRun.length() < 2) return 0
        val opener = openingRun.opener
        val spoiler = Spoiler()
        for (node in Nodes.between(opener, closingRun.closer)) {
            spoiler.appendChild(node)
        }
        opener.insertAfter(spoiler)
        return 2
    }
}

private object SpoilerExtension : Parser.ParserExtension {
    override fun extend(parserBuilder: Parser.Builder) {
        parserBuilder.customDelimiterProcessor(SpoilerDelimiterProcessor)
    }
}

/**
 * 统一的出站消息 Markdown 解析与 AST 盘古化入口。
 *
 * Telegram 与 OneBot 共享同一套解析和盘古化结果：先由 commonmark 解析为 AST，
 * 再对普通 [Text] 节点内容和跨行内标签边界（如 `中文**English**中文`、`中文`code`中文`）
 * 插入空格，代码块、行内代码内部以及裸 URL 保持原样。
 */
internal object MarkdownAst {
    private fun builder() = Parser.builder()
        .extensions(
            listOf(
                TablesExtension.create(),
                StrikethroughExtension.builder().requireTwoTildes(true).build(),
                AutolinkExtension.create(),
                SpoilerExtension,
            ),
        )

    private val parser = builder().build()
    private val telegramParser = builder()
        .customInlineContentParserFactory(DollarMathParser)
        .customBlockParserFactory(DisplayMathParser.Factory)
        .build()

    fun parseAndSpace(markdown: String): Node = parser.parse(markdown).also(::applyPanguSpacing)

    fun parseTelegram(markdown: String): Node = telegramParser.parse(markdown).also(::applyPanguSpacing)

    private fun applyPanguSpacing(container: Node) {
        // 代码块与原始 HTML 块不做任何文本改写
        if (container is FencedCodeBlock || container is IndentedCodeBlock || container is HtmlBlock) return

        // 先递归处理子节点（让嵌套 Text 都先完成内部盘古化）
        var child = container.firstChild
        while (child != null) {
            val next = child.next
            when (child) {
                is Text -> {
                    val parentLink = container as? Link
                    val isAutolinkText = parentLink != null && child.literal == parentLink.destination
                    if (!isAutolinkText && child.literal.isNotEmpty()) {
                        child.literal = Pangu.spacingText(child.literal)
                    }
                }

                is Code, is HtmlInline -> Unit
                else -> applyPanguSpacing(child)
            }
            child = next
        }

        // 再在当前容器的同级行内节点边界处补空格（插在标签之外的兄弟 Text(" ")，Telegram 与 OneBot 共用）
        var prev = container.firstChild
        while (prev != null) {
            val next = prev.next ?: break
            if (isInlineSpacingCandidate(prev) && isInlineSpacingCandidate(next)) {
                val leftChar = lastVisibleChar(prev)
                val rightChar = firstVisibleChar(next)
                if (leftChar != null && rightChar != null && needsPanguSpace(leftChar, rightChar)) {
                    prev.insertAfter(Text(" "))
                }
            }
            prev = next
        }
    }

    private fun isInlineSpacingCandidate(node: Node): Boolean = when (node) {
        is Text, is Code, is Emphasis, is StrongEmphasis, is Strikethrough, is Spoiler, is Link -> true
        is SoftLineBreak, is HardLineBreak, is Image, is HtmlInline -> false
        else -> false
    }

    private fun firstVisibleChar(node: Node): Char? = when (node) {
        is Text -> node.literal.firstOrNull()
        is Code -> node.literal.firstOrNull()
        else -> {
            var child = node.firstChild
            var found: Char? = null
            while (child != null && found == null) {
                found = firstVisibleChar(child)
                child = child.next
            }
            found
        }
    }

    private fun lastVisibleChar(node: Node): Char? = when (node) {
        is Text -> node.literal.lastOrNull()
        is Code -> node.literal.lastOrNull()
        else -> {
            var child = node.lastChild
            var found: Char? = null
            while (child != null && found == null) {
                found = lastVisibleChar(child)
                child = child.previous
            }
            found
        }
    }

    private fun needsPanguSpace(left: Char, right: Char): Boolean {
        if (left.isWhitespace() || right.isWhitespace()) return false
        return Pangu.spacingText("$left$right").length > 2
    }
}

internal fun collectPlainText(node: Node): String = buildString {
    fun walk(current: Node) {
        when (current) {
            is Text -> append(current.literal)
            is Code -> append(current.literal)
            is MathExpression -> append(current.source)
            is SoftLineBreak, is HardLineBreak -> append('\n')
            else -> {
                var child = current.firstChild
                while (child != null) {
                    walk(child)
                    child = child.next
                }
            }
        }
    }
    walk(node)
}

internal fun collapseBlankLines(text: String): String = text
    .replace(MULTI_BLANK_LINES_REGEX, "\n\n")
    .trimEnd('\n')

private val MULTI_BLANK_LINES_REGEX = Regex("\n{3,}")
