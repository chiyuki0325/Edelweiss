package ink.chyk.edelweiss.adapter.markdown

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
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
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/** 降级纯文本渲染后的分段结果：普通文本与围栏代码块交替排列。 */
sealed interface PlainTextSegment {
    data class Text(val text: String) : PlainTextSegment

    /**
     * 围栏代码块（```` ```lang ... ``` ````）。
     *
     * [code] 为去除末尾单个换行后的代码正文，[language] 为可选语言标识（`info` 首段），
     * 供 OneBot 等平台优先用 `silicon` 渲染为图片，失败时再退回 [toMarkdownFence] 纯文本。
     */
    data class CodeBlock(
        val code: String,
        val language: String? = null,
    ) : PlainTextSegment {
        fun toMarkdownFence(): String = if (language != null) {
            "```$language\n$code\n```"
        } else {
            "```\n$code\n```"
        }
    }
}

/**
 * 将 Markdown 文本经过盘古化后渲染为降级纯文本，供不支持 HTML 富文本的平台使用。
 *
 * 去掉 `**`/`*`/`#` 等 Markdown 噪音，列表转 `• ` / `N. `、引用转 `▎ `、表格转 ` | `，
 * 链接保留目标 URL（避免丢链接），代码块与行内代码内容保持原样。
 */
fun renderPlainText(markdown: String): String {
    if (markdown.isEmpty()) return ""
    val document = MarkdownAst.parseAndSpace(markdown)
    val visitor = PlainTextVisitor(extractFencedCodeBlocks = false).also { document.accept(it) }
    return collapseBlankLines(visitor.output)
}

/**
 * 与 [renderPlainText] 使用同一份盘古化 AST，但将围栏代码块拆成独立的 [PlainTextSegment.CodeBlock]，
 * 供 OneBot 在发送时用 `silicon` 将代码块渲染成图片段。
 *
 * 引用块内部的代码块仍保持内联文本，不打断引用结构。
 */
fun renderPlainTextSegments(markdown: String): List<PlainTextSegment> {
    if (markdown.isEmpty()) return emptyList()
    val document = MarkdownAst.parseAndSpace(markdown)
    val visitor = PlainTextVisitor(extractFencedCodeBlocks = true).also { document.accept(it) }
    return visitor.finishSegments()
}

private class PlainTextVisitor(
    private val extractFencedCodeBlocks: Boolean,
) : AbstractVisitor() {
    private val out = StringBuilder()
    private val segments = mutableListOf<PlainTextSegment>()
    private var listDepth = 0
    private val orderedCounters = ArrayDeque<Int>()

    val output: String get() = out.toString()

    fun finishSegments(): List<PlainTextSegment> {
        flushTextSegment()
        return segments.toList()
    }

    private fun flushTextSegment() {
        if (out.isEmpty()) return
        val normalized = collapseBlankLines(out.toString()).trim('\n')
        out.setLength(0)
        if (normalized.isNotEmpty()) {
            segments += PlainTextSegment.Text(normalized)
        }
    }

    override fun visit(text: Text) {
        out.append(text.literal)
    }

    override fun visit(paragraph: Paragraph) {
        visitChildren(paragraph)
        val inTightList = (paragraph.parent is ListItem) &&
            (paragraph.parent.parent as? ListBlock)?.isTight == true
        if (!inTightList) {
            out.append('\n')
        }
    }

    override fun visit(heading: Heading) {
        visitChildren(heading)
        out.append('\n')
    }

    override fun visit(emphasis: Emphasis) = visitChildren(emphasis)

    override fun visit(strongEmphasis: StrongEmphasis) = visitChildren(strongEmphasis)

    override fun visit(code: Code) {
        out.append('`').append(code.literal).append('`')
    }

    override fun visit(fencedCodeBlock: FencedCodeBlock) {
        val code = fencedCodeBlock.literal.removeSuffix("\n")
        if (!extractFencedCodeBlocks) {
            out.append(code).append('\n')
            return
        }
        flushTextSegment()
        val language = fencedCodeBlock.info
            ?.trim()
            ?.split(WHITESPACE_REGEX)
            ?.firstOrNull()
            ?.takeIf { it.isNotEmpty() }
        segments += PlainTextSegment.CodeBlock(code = code, language = language)
    }

    override fun visit(indentedCodeBlock: IndentedCodeBlock) {
        out.append(indentedCodeBlock.literal.removeSuffix("\n")).append('\n')
    }

    override fun visit(link: Link) {
        val label = collectPlainText(link).trim()
        val dest = link.destination.orEmpty()
        when {
            label.isEmpty() || label == dest -> out.append(dest)
            dest.isEmpty() -> out.append(label)
            else -> out.append(label).append(" (").append(dest).append(')')
        }
    }

    override fun visit(image: Image) {
        val src = image.destination.orEmpty()
        val alt = collectPlainText(image).trim()
        when {
            alt.isEmpty() -> out.append(src)
            src.isEmpty() -> out.append(alt)
            else -> out.append(alt).append(" (").append(src).append(')')
        }
    }

    override fun visit(blockQuote: BlockQuote) {
        val nested = PlainTextVisitor(extractFencedCodeBlocks = false)
        var child = blockQuote.firstChild
        while (child != null) {
            child.accept(nested)
            child = child.next
        }
        val inner = collapseBlankLines(nested.output)
        val prefixed = inner.split('\n').joinToString("\n") { line ->
            if (line.isEmpty()) "▎" else "▎ $line"
        }
        out.append(prefixed).append('\n')
    }

    override fun visit(bulletList: BulletList) {
        if (listDepth > 0) out.append('\n')
        listDepth++
        orderedCounters.addLast(-1)
        visitChildren(bulletList)
        orderedCounters.removeLast()
        listDepth--
    }

    override fun visit(orderedList: OrderedList) {
        if (listDepth > 0) out.append('\n')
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
        visitChildren(listItem)
        if (!out.endsWith('\n')) {
            out.append('\n')
        }
    }

    override fun visit(thematicBreak: ThematicBreak) {
        out.append("———\n")
    }

    override fun visit(hardLineBreak: HardLineBreak) {
        out.append('\n')
    }

    override fun visit(softLineBreak: SoftLineBreak) {
        out.append('\n')
    }

    override fun visit(htmlInline: HtmlInline) {
        out.append(htmlInline.literal)
    }

    override fun visit(htmlBlock: HtmlBlock) {
        out.append(htmlBlock.literal.removeSuffix("\n")).append('\n')
    }

    override fun visit(customNode: CustomNode) {
        when (customNode) {
            is Strikethrough, is Spoiler, is TableHead, is TableBody -> visitChildren(customNode)
            is TableRow -> renderTableRow(customNode)
            else -> visitChildren(customNode)
        }
    }

    override fun visit(customBlock: CustomBlock) {
        when (customBlock) {
            is TableBlock -> visitChildren(customBlock)
            else -> visitChildren(customBlock)
        }
    }

    private fun renderTableRow(row: TableRow) {
        var cell = row.firstChild
        var index = 0
        while (cell != null) {
            if (cell is TableCell) {
                if (index > 0) out.append(" | ")
                visitChildren(cell)
                index++
            }
            cell = cell.next
        }
        out.append('\n')
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
