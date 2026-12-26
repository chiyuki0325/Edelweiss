package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.LlmTool

/**
 * 轻量本地 token 估算器。
 *
 * 用于三个场景：
 * 1. 发请求前和 step 结束时估算上下文占用（含工具 schema），判断是否触达压缩或物理窗口红线；
 * 2. 模型提供商未返回 `usage.inputTokens`（为 0）时，作为触发自动压缩的回落估算；
 * 3. 压缩切片时估算保留窗口 `workingWindowTokens` 以及超窗掐头后的前缀预算。
 */
object TokenEstimator {
    private const val MESSAGE_OVERHEAD_TOKENS = 4L
    private const val IMAGE_TOKENS = 256L

    fun estimateContext(system: String?, messages: List<LlmMessage>): Long {
        var total = if (system.isNullOrEmpty()) 0L else MESSAGE_OVERHEAD_TOKENS + estimateText(system)
        for (message in messages) {
            total += estimateMessage(message)
        }
        return total
    }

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

    fun estimateEntry(entry: TimelineEntry, renderMetadata: WorkMetadataRenderer = { "" }): Long {
        var total = 0L
        for (message in entry.toMessages(renderMetadata)) {
            total += estimateMessage(message)
        }
        return total
    }

    fun estimateMessage(message: LlmMessage): Long = when (message) {
        is LlmMessage.Developer -> MESSAGE_OVERHEAD_TOKENS + estimateText(message.content)
        is LlmMessage.User -> MESSAGE_OVERHEAD_TOKENS + message.content.sumOf(::estimateInput)
        is LlmMessage.Assistant -> MESSAGE_OVERHEAD_TOKENS + message.content.sumOf(::estimateOutput)
        is LlmMessage.ToolResult ->
            MESSAGE_OVERHEAD_TOKENS + estimateText(message.callId) + message.content.sumOf(::estimateInput)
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

    private fun estimateInput(content: LlmInputContent): Long = when (content) {
        is LlmInputContent.Text -> estimateText(content.text)
        is LlmInputContent.Image -> IMAGE_TOKENS
    }

    private fun estimateOutput(content: LlmOutputContent): Long = when (content) {
        is LlmOutputContent.Text -> estimateText(content.text)
        is LlmOutputContent.Refusal -> estimateText(content.refusal)
        is LlmOutputContent.Reasoning -> estimateText(content.text)
        is LlmOutputContent.ToolCall ->
            MESSAGE_OVERHEAD_TOKENS + estimateText(content.name) + estimateText(content.arguments.toString())
    }
}
