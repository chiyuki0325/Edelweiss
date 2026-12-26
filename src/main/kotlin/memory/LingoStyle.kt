package ink.chyk.edelweiss.memory

private val clauseBreak = Regex("[，,；;。！？!?：:]+")
private val heading = Regex("""^#{1,6}\s""")

internal fun fragmentedLingoLine(markdown: String): Int? {
    var consecutive = 0
    for ((index, raw) in markdown.lineSequence().withIndex()) {
        val line = messageReference.replace(raw, "").trim()
        if (line.isBlank() || heading.containsMatchIn(line) || line.startsWith('>')) {
            consecutive = 0
            continue
        }
        for (clause in line.split(clauseBreak)) {
            val length = clause.count(Char::isLetterOrDigit)
            if (length == 0) continue
            consecutive = if (length in 3..6 && clause.any { it in '\u4e00'..'\u9fff' }) consecutive + 1 else 0
            if (consecutive == 3) return index + 1
        }
    }
    return null
}
