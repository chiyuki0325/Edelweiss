package ink.chyk.edelweiss.adapter.markdown

import ink.chyk.edelweiss.util.escapeXmlAttr
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/**
 * 将 Markdown 文本经过盘古化后渲染为 Telegram `parse_mode: HTML` 格式。
 *
 * 当 [foldLongMessage] 为 true 且估算纯文本长度超过 [FOLD_THRESHOLD]（非 ASCII 按 2 计）时，
 * 外层包一层 `<blockquote expandable>` 折叠长消息；若正文原本包含引用块，则自动将内层引用
 * 降级为 `▎ ` 前缀，避免触发 Telegram 不允许嵌套 `<blockquote>` 的 400 错误。
 */
fun renderTelegramHtml(
    markdown: String,
    foldLongMessage: Boolean = true,
): String {
    return renderStandardHtml(MarkdownAst.parseTelegram(markdown), foldLongMessage)
}

internal fun renderStandardHtml(document: Node, foldLongMessage: Boolean): String {
    val firstPass = TelegramHtmlVisitor(degradeBlockQuotes = false).also { document.accept(it) }
    val html = collapseBlankLines(firstPass.output)
    if (!foldLongMessage) return html

    val estimatedLength = estimateDisplayLength(firstPass.plainText)
    if (estimatedLength <= FOLD_THRESHOLD) return html

    // Telegram 不支持嵌套 <blockquote>，外层需要折叠时把内层引用降级为前缀符号
    val body = if (firstPass.hasBlockQuote) {
        val degraded = TelegramHtmlVisitor(degradeBlockQuotes = true).also { document.accept(it) }
        collapseBlankLines(degraded.output)
    } else {
        html
    }
    return "<blockquote expandable>$body</blockquote>"
}

private const val FOLD_THRESHOLD = 1024

private fun estimateDisplayLength(plainText: String): Int {
    var total = 0
    for (ch in plainText) {
        total += if (ch.code > 127) 2 else 1
    }
    return total
}

private class TelegramHtmlVisitor(
    private val degradeBlockQuotes: Boolean,
) : AbstractVisitor() {
    private val out = StringBuilder()
    private val plain = StringBuilder()
    private var listDepth = 0
    private val orderedCounters = ArrayDeque<Int>()
    var hasBlockQuote: Boolean = false
        private set

    val output: String get() = out.toString()
    val plainText: String get() = plain.toString()

    override fun visit(text: Text) {
        out.append(escapeXmlAttr(text.literal))
        plain.append(text.literal)
    }

    override fun visit(paragraph: Paragraph) {
        visitChildren(paragraph)
        val inTightList = (paragraph.parent is ListItem) &&
            (paragraph.parent.parent as? ListBlock)?.isTight == true
        if (!inTightList) {
            appendNewline()
        }
    }

    override fun visit(heading: Heading) {
        out.append("<b>")
        visitChildren(heading)
        out.append("</b>\n")
        plain.append('\n')
    }

    override fun visit(emphasis: Emphasis) {
        out.append("<i>")
        visitChildren(emphasis)
        out.append("</i>")
    }

    override fun visit(strongEmphasis: StrongEmphasis) {
        out.append("<b>")
        visitChildren(strongEmphasis)
        out.append("</b>")
    }

    override fun visit(code: Code) {
        out.append("<code>").append(escapeXmlAttr(code.literal)).append("</code>")
        plain.append(code.literal)
    }

    override fun visit(fencedCodeBlock: FencedCodeBlock) {
        val lang = fencedCodeBlock.info
            ?.trim()
            ?.split(WHITESPACE_REGEX)
            ?.firstOrNull()
            ?.takeIf { it.isNotEmpty() }
        val body = fencedCodeBlock.literal.removeSuffix("\n")
        val escaped = escapeXmlAttr(body)
        if (lang != null) {
            out.append("<pre><code class=\"language-").append(escapeXmlAttr(lang)).append("\">")
                .append(escaped)
                .append("</code></pre>\n")
        } else {
            out.append("<pre>").append(escaped).append("</pre>\n")
        }
        plain.append(body).append('\n')
    }

    override fun visit(indentedCodeBlock: IndentedCodeBlock) {
        val body = indentedCodeBlock.literal.removeSuffix("\n")
        out.append("<pre>").append(escapeXmlAttr(body)).append("</pre>\n")
        plain.append(body).append('\n')
    }

    override fun visit(link: Link) {
        out.append("<a href=\"").append(escapeXmlAttr(link.destination)).append("\">")
        visitChildren(link)
        out.append("</a>")
    }

    override fun visit(image: Image) {
        val src = image.destination.orEmpty()
        val alt = collectPlainText(image).trim()
        if (alt.isNotEmpty()) {
            out.append("<a href=\"").append(escapeXmlAttr(src)).append("\">")
                .append(escapeXmlAttr(alt))
                .append("</a>")
            plain.append(alt)
        } else {
            out.append(escapeXmlAttr(src))
            plain.append(src)
        }
    }

    override fun visit(blockQuote: BlockQuote) {
        // Telegram 禁止嵌套 <blockquote>，引用块内部的嵌套引用一律降级为前缀符号
        val nested = TelegramHtmlVisitor(degradeBlockQuotes = true)
        var child = blockQuote.firstChild
        while (child != null) {
            child.accept(nested)
            child = child.next
        }
        val innerHtml = collapseBlankLines(nested.output)
        val innerPlain = collapseBlankLines(nested.plainText)
        if (degradeBlockQuotes) {
            val prefixed = innerHtml.split('\n').joinToString("\n") { line ->
                if (line.isEmpty()) "▎" else "▎ $line"
            }
            out.append(prefixed).append('\n')
            plain.append(innerPlain).append('\n')
        } else {
            hasBlockQuote = true
            out.append("<blockquote>").append(innerHtml).append("</blockquote>\n")
            plain.append(innerPlain).append('\n')
        }
    }

    override fun visit(bulletList: BulletList) {
        val nested = listDepth > 0
        if (nested) appendNewline()
        listDepth++
        orderedCounters.addLast(-1)
        visitChildren(bulletList)
        orderedCounters.removeLast()
        listDepth--
    }

    override fun visit(orderedList: OrderedList) {
        val nested = listDepth > 0
        if (nested) appendNewline()
        listDepth++
        orderedCounters.addLast(orderedList.markerStartNumber ?: 1)
        visitChildren(orderedList)
        orderedCounters.removeLast()
        listDepth--
    }

    override fun visit(listItem: ListItem) {
        val indent = "  ".repeat((listDepth - 1).coerceAtLeast(0))
        val counter = orderedCounters.lastOrNull() ?: -1
        val prefix = if (counter >= 0) {
            orderedCounters[orderedCounters.lastIndex] = counter + 1
            "$indent$counter. "
        } else {
            "$indent• "
        }
        out.append(prefix)
        plain.append(prefix)
        visitChildren(listItem)
        if (!out.endsWith('\n')) {
            appendNewline()
        }
    }

    override fun visit(thematicBreak: ThematicBreak) {
        out.append("———\n")
        plain.append("———\n")
    }

    override fun visit(hardLineBreak: HardLineBreak) = appendNewline()

    override fun visit(softLineBreak: SoftLineBreak) = appendNewline()

    override fun visit(htmlInline: HtmlInline) {
        out.append(escapeXmlAttr(htmlInline.literal))
        plain.append(htmlInline.literal)
    }

    override fun visit(htmlBlock: HtmlBlock) {
        val body = htmlBlock.literal.removeSuffix("\n")
        out.append(escapeXmlAttr(body)).append('\n')
        plain.append(body).append('\n')
    }

    override fun visit(customNode: CustomNode) {
        when (customNode) {
            is Strikethrough -> {
                out.append("<s>")
                visitChildren(customNode)
                out.append("</s>")
            }

            is Spoiler -> {
                out.append("<tg-spoiler>")
                visitChildren(customNode)
                out.append("</tg-spoiler>")
            }

            is MathExpression -> {
                val tag = if (customNode.display) "pre" else "code"
                out.append("<$tag>").append(escapeXmlAttr(customNode.source)).append("</$tag>")
                plain.append(customNode.source)
            }
            is TableRow -> renderTableRow(customNode)
            is TableHead, is TableBody -> visitChildren(customNode)
            else -> visitChildren(customNode)
        }
    }

    override fun visit(customBlock: CustomBlock) {
        when (customBlock) {
            is DisplayMath -> {
                val body = customBlock.literal()
                if (customBlock.isFormula) out.append("<pre>")
                out.append(escapeXmlAttr(body))
                if (customBlock.isFormula) out.append("</pre>")
                plain.append(body)
                appendNewline()
            }
            else -> visitChildren(customBlock)
        }
    }

    private fun renderTableRow(row: TableRow) {
        var cell = row.firstChild
        var index = 0
        while (cell != null) {
            if (cell is TableCell) {
                if (index > 0) {
                    out.append(" | ")
                    plain.append(" | ")
                }
                if (cell.isHeader) out.append("<b>")
                visitChildren(cell)
                if (cell.isHeader) out.append("</b>")
                index++
            }
            cell = cell.next
        }
        appendNewline()
    }

    private fun appendNewline() {
        out.append('\n')
        plain.append('\n')
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
