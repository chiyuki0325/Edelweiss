package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.timeline.AgentStep
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent

/**
 * step journal 的只读裁剪视图：丢掉放旧了的、模型没有调用工具的 step，并把放旧了的超长工具结果收短。
 *
 * 两条规则移植自旧版 Edelweiss 的 `trimStaleNoToolCallTRs` 和 `trimToolResults`，单位从旧版的
 * TurnResponse 换成 step（旧版的一条 TurnResponse 就是一次模型调用连同它触发的工具结果，等同于这里的
 * [AgentStep]）。
 *
 * 裁剪只作用于交给模型的视图，journal 里始终保留原始记录，每次组装上下文都从原始记录重算一遍。
 * 因此被丢掉的 step、被收短的结果不会重新出现，冷启动后看到的也是同一份视图。
 *
 * 开关由 `chat.trimStaleSteps` 控制，默认关闭；为什么做成开关、开着要付什么代价，见该配置项的注释。
 */
internal object StepHistoryTrimmer {
    /** 保留最近多少个没有工具调用的 step。 */
    private const val KEEP_NO_TOOL_CALL_STEPS = 5

    /** 工具结果的文本超过多少字符算超长。 */
    private const val TOOL_RESULT_TRIM_THRESHOLD = 512

    /** 保留最近多少个超长工具结果不收短。 */
    private const val KEEP_RECENT_OVERSIZED = 5

    /** 收短超长工具结果时，头尾各留多少字符。 */
    private const val TRIM_EDGE_CHARS = 200

    fun trim(steps: List<AgentStep>): List<AgentStep> {
        val kept = dropStaleNoToolCallSteps(steps)
        return trimAgedToolResults(kept)
    }

    /** 只留最近 [KEEP_NO_TOOL_CALL_STEPS] 个没有工具调用的 step，更早的整步丢掉。 */
    private fun dropStaleNoToolCallSteps(steps: List<AgentStep>): List<AgentStep> {
        val noToolIndices = steps.mapIndexedNotNull { index, step ->
            index.takeIf { !hasToolCalls(step) }
        }
        if (noToolIndices.size <= KEEP_NO_TOOL_CALL_STEPS) return steps
        val dropped = noToolIndices.dropLast(KEEP_NO_TOOL_CALL_STEPS).toSet()
        return steps.filterIndexed { index, _ -> index !in dropped }
    }

    /** 把最旧的超长工具结果收短；最近 [KEEP_RECENT_OVERSIZED] 个保持原样。 */
    private fun trimAgedToolResults(steps: List<AgentStep>): List<AgentStep> {
        val oversized = buildList {
            for ((stepIndex, step) in steps.withIndex()) {
                for ((entryIndex, entry) in step.entries.withIndex()) {
                    if (entry is StepEntry.ToolResult && isOversized(entry)) add(stepIndex to entryIndex)
                }
            }
        }
        if (oversized.size <= KEEP_RECENT_OVERSIZED) return steps
        val toTrim = oversized.dropLast(KEEP_RECENT_OVERSIZED).groupBy({ it.first }, { it.second })
        return steps.mapIndexed { stepIndex, step ->
            val entryIndices = toTrim[stepIndex] ?: return@mapIndexed step
            step.copy(
                entries = step.entries.mapIndexed { entryIndex, entry ->
                    if (entryIndex in entryIndices && entry is StepEntry.ToolResult) trimToolResult(entry) else entry
                },
            )
        }
    }

    private fun hasToolCalls(step: AgentStep): Boolean = step.entries.any { entry ->
        entry is StepEntry.Assistant && entry.content.any { it is LlmOutputContent.ToolCall }
    }

    private fun joinedText(result: StepEntry.ToolResult): String =
        result.content.filterIsInstance<LlmInputContent.Text>().joinToString("\n") { it.text }

    /** 文本过长，或者带着没有降过精度的图片。 */
    private fun isOversized(result: StepEntry.ToolResult): Boolean =
        joinedText(result).length > TOOL_RESULT_TRIM_THRESHOLD ||
            result.content.any { it is LlmInputContent.Image && it.detail != ImageDetail.LOW }

    /**
     * 图片统一降成 LOW；文本超长时合并成一段，头尾各留 [TRIM_EDGE_CHARS] 字符，中间换成省略标记。
     *
     * 工具结果里由 [ToolOutputLimiter] 写下的「完整输出在哪个文件」在文本最前面，通常落在保留的头部里。
     */
    private fun trimToolResult(result: StepEntry.ToolResult): StepEntry.ToolResult {
        val joined = joinedText(result)
        val trimmedText = if (joined.length > TOOL_RESULT_TRIM_THRESHOLD) trimLongText(joined) else null
        var textEmitted = false
        val content = result.content.flatMap { part ->
            when (part) {
                is LlmInputContent.Image -> listOf(part.copy(detail = ImageDetail.LOW))
                is LlmInputContent.Text -> when {
                    trimmedText == null -> listOf(part)
                    textEmitted -> emptyList()
                    else -> {
                        textEmitted = true
                        listOf(LlmInputContent.Text(trimmedText))
                    }
                }
            }
        }
        return result.copy(content = content)
    }

    private fun trimLongText(text: String): String {
        var prefix = text.take(TRIM_EDGE_CHARS)
        // 末尾落在代理对中间时退一格，避免截出半个码点。
        if (prefix.last().isHighSurrogate()) prefix = prefix.dropLast(1)
        var suffix = text.takeLast(TRIM_EDGE_CHARS)
        if (suffix.first().isLowSurrogate()) suffix = suffix.drop(1)
        return "$prefix\n... [trimmed ${text.length} chars] ...\n$suffix"
    }
}
