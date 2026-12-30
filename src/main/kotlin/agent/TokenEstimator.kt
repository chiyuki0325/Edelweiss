package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmTool

object TokenEstimator {
    private const val MESSAGE_OVERHEAD_TOKENS = 4L

    fun estimateTools(tools: List<LlmTool>): Long {
        var total = 0L
        for (tool in tools) {
            total += MESSAGE_OVERHEAD_TOKENS +
                estimateText(tool.name) +
                (tool.description?.let(::estimateText) ?: 0L) +
                estimateText(tool.parameters.toString())
        }
        return total
    }

    fun estimateText(text: String): Long {
        if (text.isEmpty()) return 0L
        var asciiChars = 0L
        var nonAsciiChars = 0L
        for (ch in text) {
            if (ch.code < 128) asciiChars++ else nonAsciiChars++
        }
        // 英文/ASCII 约 4 字符 1 token，中日韩等非 ASCII 字符保守按约 0.7 token/字估算。
        val asciiTokens = (asciiChars + 3) / 4
        val nonAsciiTokens = (nonAsciiChars * 7 + 9) / 10
        return asciiTokens + nonAsciiTokens
    }

}
