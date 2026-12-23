package ink.chyk.edelweiss.adapter.markdown

import ink.chyk.edelweiss.util.escapeXmlAttr
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.*

internal sealed interface TelegramText {
    val html: String
    data class Standard(override val html: String) : TelegramText
    data class Rich(override val html: String) : TelegramText
}

internal fun renderTelegramMessage(markdown: String): TelegramText {
    val document = MarkdownAst.parseTelegram(markdown)
    if (requiresRichMessage(document)) return TelegramText.Rich(renderRich(document))
    return TelegramText.Standard(renderStandardHtml(document, foldLongMessage = true))
}

private fun Node.children() = generateSequence(firstChild) { it.next }

// 单独的列表仍用普通消息的项目符号。正文中已有表格或公式时，列表随整条消息使用原生排版。
private fun requiresRichMessage(node: Node): Boolean = when (node) {
    is Heading, is ThematicBreak, is TableBlock, is MathExpression -> true
    is DisplayMath -> node.isFormula
    is Image -> false
    else -> node.children().any(::requiresRichMessage)
}

private fun renderRich(node: Node): String {
    fun children() = node.children().joinToString("", transform = ::renderRich)
    fun wrap(tag: String) = "<$tag>${children()}</$tag>"
    fun pre(source: String) = "<pre>${escapeXmlAttr(source.removeSuffix("\n"))}</pre>"

    return when (node) {
        is Paragraph -> renderParagraph(node)
        is Heading -> wrap("h${node.level}")
        is ThematicBreak -> "<hr/>"
        is BlockQuote -> wrap("blockquote")
        is BulletList -> wrap("ul")
        is OrderedList -> {
            val start = node.markerStartNumber?.takeIf { it != 1 }?.let { " start=\"$it\"" }.orEmpty()
            "<ol$start>${children()}</ol>"
        }
        is ListItem -> wrap("li")
        is TableBlock -> wrap("table")
        is TableRow -> wrap("tr")
        is TableCell -> {
            val tag = if (node.isHeader) "th" else "td"
            val align = node.alignment?.let { " align=\"${it.name.lowercase()}\"" }.orEmpty()
            "<$tag$align>${children()}</$tag>"
        }
        is DisplayMath -> if (node.isFormula) {
            "<tg-math-block>${escapeXmlAttr(node.source)}</tg-math-block>"
        } else pre(node.literal())
        is FencedCodeBlock -> {
            val lang = node.info.orEmpty().trim().takeWhile { !it.isWhitespace() }
            if (lang.isEmpty()) pre(node.literal) else {
                val body = escapeXmlAttr(node.literal.removeSuffix("\n"))
                "<pre><code class=\"language-${escapeXmlAttr(lang)}\">$body</code></pre>"
            }
        }
        is IndentedCodeBlock -> pre(node.literal)
        is HtmlBlock -> "<p>${escapeXmlAttr(node.literal.trimEnd('\n')).replace("\n", "<br>")}</p>"
        is HtmlInline -> escapeXmlAttr(node.literal)
        is Text -> escapeXmlAttr(node.literal)
        is SoftLineBreak, is HardLineBreak -> "<br>"
        is StrongEmphasis -> wrap("b")
        is Emphasis -> wrap("i")
        is Strikethrough -> wrap("s")
        is Spoiler -> wrap("tg-spoiler")
        is Code -> "<code>${escapeXmlAttr(node.literal)}</code>"
        is MathExpression -> "<tg-math>${escapeXmlAttr(node.source)}</tg-math>"
        is Link -> "<a href=\"${escapeXmlAttr(node.destination)}\">${children()}</a>"
        is Image -> {
            val alt = collectPlainText(node).trim()
            val url = escapeXmlAttr(node.destination)
            if (alt.isEmpty()) url else "<a href=\"$url\">${escapeXmlAttr(alt)}</a>"
        }
        else -> children()
    }
}

// 同一段 Markdown 里的 $$…$$ 在 Telegram 中独占一个块，表格单元格等行内容器只允许行内公式。
private fun renderParagraph(paragraph: Paragraph): String = buildString {
    val inline = StringBuilder()
    fun flush() {
        if (inline.isEmpty()) return
        append("<p>").append(inline).append("</p>")
        inline.clear()
    }
    for (child in paragraph.children()) {
        if (child is MathExpression && child.display) {
            flush()
            append("<tg-math-block>").append(escapeXmlAttr(child.source)).append("</tg-math-block>")
        } else if (child is SoftLineBreak || child is HardLineBreak) {
            if (inline.isNotEmpty() && (child.next as? MathExpression)?.display != true) inline.append("<br>")
        } else {
            inline.append(renderRich(child))
        }
    }
    flush()
}
