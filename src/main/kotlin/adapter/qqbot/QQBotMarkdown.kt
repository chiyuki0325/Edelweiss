package ink.chyk.edelweiss.adapter.qqbot

/**
 * 按 QQ 单条消息的长度上限切分 Markdown。
 *
 * 优先按行切，围栏代码块和 GFM 表格尽量整块保留；单行超过上限时才硬切。
 * 每块分别发送，因此一次很长的回复会占用多个被动回复序号。
 */
internal fun chunkQQBotMarkdown(text: String, limit: Int = QQ_BOT_TEXT_LIMIT): List<String> {
    require(limit > 0) { "QQ Bot text limit must be positive" }
    if (text.isEmpty()) return emptyList()
    if (text.length <= limit) return listOf(text)

    val chunks = mutableListOf<String>()
    val current = StringBuilder()
    val table = mutableListOf<String>()
    var inCodeBlock = false

    fun flush() {
        if (current.isNotEmpty()) {
            chunks += current.toString()
            current.clear()
        }
    }

    fun appendLine(line: String) {
        if (line.length > limit) {
            flush()
            line.chunked(limit).forEach { chunks += it }
            return
        }
        when {
            current.isEmpty() -> current.append(line)
            current.length + 1 + line.length <= limit -> current.append('\n').append(line)
            else -> {
                flush()
                current.append(line)
            }
        }
    }

    fun flushTable() {
        if (table.isEmpty()) return
        val block = table.joinToString("\n")
        table.clear()
        when {
            block.length > limit -> {
                flush()
                block.split('\n').forEach(::appendLine)
            }

            current.isEmpty() -> current.append(block)
            current.length + 1 + block.length <= limit -> current.append('\n').append(block)
            else -> {
                flush()
                current.append(block)
            }
        }
    }

    for (line in text.split('\n')) {
        if (line.startsWith("```")) {
            flushTable()
            inCodeBlock = !inCodeBlock
            appendLine(line)
            continue
        }
        if (inCodeBlock) {
            appendLine(line)
            continue
        }
        if (line.startsWith("|") && line.endsWith("|")) {
            table += line
            continue
        }
        flushTable()
        appendLine(line)
    }
    flushTable()
    flush()
    return chunks
}

internal const val QQ_BOT_TEXT_LIMIT = 4_500
