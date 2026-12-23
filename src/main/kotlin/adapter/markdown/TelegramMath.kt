package ink.chyk.edelweiss.adapter.markdown

import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.Text
import org.commonmark.parser.SourceLine
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.AbstractBlockParserFactory
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState

internal class MathExpression(val source: String, val display: Boolean) : CustomNode()

// 在 CommonMark 处理强调、反斜杠转义和盘古化之前读出公式源码。
internal object DollarMathParser : InlineContentParserFactory {
    override fun getTriggerCharacters() = setOf('$')

    override fun create() = InlineContentParser { parse(it.scanner()) }

    private fun parse(scanner: Scanner): ParsedInline? {
        val count = scanner.matchMultiple('$')
        if (count > 2) return ParsedInline.of(Text("$".repeat(count)), scanner.position())
        if (count == 1 && scanner.peek().isWhitespace()) return null
        val start = scanner.position()
        while (scanner.hasNext()) {
            when (scanner.peek()) {
                '\n' -> if (count == 1) return null else scanner.next()
                '\\' -> {
                    scanner.next()
                    if (scanner.peek() == '$' || scanner.peek() == '\\') scanner.next()
                }
                '$' -> {
                    val end = scanner.position()
                    if (scanner.matchMultiple('$') != count) return null
                    val body = scanner.getSource(start, end).content
                    if (body.isBlank()) return null
                    // “$5 到 $10” 里的第二个美元符号属于下一个价格。
                    if (count == 1 && (body.last().isWhitespace() || scanner.peek().isDigit())) return null
                    return ParsedInline.of(MathExpression(body.trim(), count == 2), scanner.position())
                }
                else -> scanner.next()
            }
        }
        return null
    }
}

internal class DisplayMath : CustomBlock() {
    var source = ""
    var closed = false
    val isFormula get() = closed && source.isNotBlank()

    fun literal(): String = when {
        isFormula -> source
        closed -> "$$\n$source\n$$"
        else -> "$$\n$source"
    }
}

// 独占一行的 $$ 之间可以包含空行、缩进和以减号开头的算式，保留这些行的原文。
internal class DisplayMathParser : AbstractBlockParser() {
    private val math = DisplayMath()
    private val lines = mutableListOf<String>()

    override fun getBlock() = math

    override fun tryContinue(state: ParserState): BlockContinue {
        if (!isFence(state)) return BlockContinue.atIndex(state.index)
        math.closed = true
        return BlockContinue.finished()
    }

    override fun addLine(line: SourceLine) {
        lines.add(line.content.toString())
    }

    override fun closeBlock() {
        math.source = lines.drop(1).joinToString("\n")
    }

    internal object Factory : AbstractBlockParserFactory() {
        override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
            if (state.indent >= 4 || !isFence(state)) return null
            return BlockStart.of(DisplayMathParser()).atIndex(state.nextNonSpaceIndex + 2)
        }
    }
}

private fun isFence(state: ParserState): Boolean {
    val line = state.line.content
    val start = state.nextNonSpaceIndex
    return start < line.length && line[start] == '$' && line.substring(start).trimEnd() == "$$"
}
