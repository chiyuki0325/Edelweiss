package ink.chyk.edelweiss.agent.tool

import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 统一限制工具的文本输出字节数，避免单次超长结果撑爆模型上下文。
 *
 * 聊天场景高频触发 web_fetch 等无法靠命令行重定向重跑的工具，因此超限时由框架把完整原文
 * 通过 [runtime] 落盘到工作区的 `scratchpad`，并向模型返回「前 50% + 中间省略指标 + 后 50%」的纯文本视图。
 */
class ToolOutputLimiter(
    private val runtime: WorkspaceRuntime? = null,
) {
    suspend fun limitOutcome(
        toolName: String,
        outcome: ToolOutcome,
        maxBytes: Int,
    ): ToolOutcome {
        require(maxBytes > 0) { "maxBytes must be positive" }
        var changed = false
        val updated = outcome.content.map { part ->
            when (part) {
                is LlmInputContent.Text -> {
                    val limited = limitText(toolName, part.text, maxBytes)
                    if (limited !== part.text) changed = true
                    LlmInputContent.Text(limited)
                }

                is LlmInputContent.Image -> part
            }
        }
        return if (changed) outcome.copy(content = updated) else outcome
    }

    /**
     * 截断超过 [maxBytes] 的文本。
     *
     * [existingScratchpadPath] 用于完整输出已经由调用方写入工作区文件的场景；此时超限只向模型返回该路径，
     * 不再通过 [runtime] 保存第二份全文。
     */
    suspend fun limitText(
        toolName: String,
        content: String,
        maxBytes: Int,
        existingScratchpadPath: String? = null,
    ): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val totalBytes = content.toByteArray(Charsets.UTF_8).size
        if (totalBytes <= maxBytes) return content

        val totalLines = countLines(content)
        var savedPath: String? = existingScratchpadPath
        var saveError: String? = null
        if (savedPath == null && runtime != null) {
            try {
                savedPath = saveToWorkspace(runtime, toolName, content)
            } catch (error: Exception) {
                saveError = error.message ?: error::class.simpleName
            }
        }

        val fullOutputInfo = when {
            savedPath != null -> ". Full output: $savedPath"
            saveError != null -> ". Failed to save full output: $saveError"
            else -> ""
        }
        val header = "[Output truncated: $totalBytes bytes, $totalLines lines (limit: $maxBytes bytes)$fullOutputInfo]\n"
        // 省略标记的长度随被截掉的字节数和行号变化，先用上界预留，再按剩余预算做 50%/50% 头尾截断。
        // 这样调用方在截断结果前再拼 `exit_code` 等头信息时，也不会把总字节数顶出预算。
        val markerUpperBound = "... [$totalBytes bytes omitted, lines 1-$totalLines] ..."
        val contentBudget = maxBytes - utf8ByteCount(header) - utf8ByteCount(markerUpperBound) - 2
        if (contentBudget <= 0) return truncateHeadByUtf8Bytes(header, maxBytes)

        val leftBudget = contentBudget / 2
        val rightBudget = contentBudget - leftBudget
        val split = splitMiddleByUtf8Bytes(content, leftBudget, rightBudget)
        val omittedBytes = totalBytes - split.prefixBytes - split.suffixBytes
        val lineRange = formatOmittedLineRange(
            totalLines = totalLines,
            prefix = split.prefix,
            middle = split.middle,
            suffix = split.suffix,
        )
        val omittedMarker = "... [$omittedBytes bytes omitted$lineRange] ..."

        return buildString {
            append(header)
            if (split.prefix.isNotEmpty()) {
                append(split.prefix)
                if (!split.prefix.endsWith('\n')) append('\n')
            }
            append(omittedMarker)
            if (split.suffix.isNotEmpty()) {
                if (!split.suffix.startsWith('\n')) append('\n')
                append(split.suffix)
            }
        }
    }

    private suspend fun saveToWorkspace(
        workspace: WorkspaceRuntime,
        toolName: String,
        content: String,
    ): String {
        val path = allocateToolOutputPath(workspace, toolName)
        workspace.writeFile(path, content.toByteArray(Charsets.UTF_8))
        return path
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 10_240
    }
}

private val SAFE_NAME_REGEX = Regex("[^A-Za-z0-9_-]")
private val OUTPUT_DATE_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM/dd")

internal fun allocateToolOutputPath(workspace: WorkspaceRuntime, toolName: String): String {
    val baseDir = workspace.config.scratchpad.trimEnd('/')
    val date = LocalDate.now().format(OUTPUT_DATE_FORMAT)
    val safeName = toolName.replace(SAFE_NAME_REGEX, "_").take(48).ifEmpty { "tool" }
    val fileName = "$safeName-${UUID.randomUUID().toString().take(8)}.txt"
    return "$baseDir/output-$date/$fileName"
}

private data class MiddleSplit(
    val prefix: String,
    val middle: String,
    val suffix: String,
    val prefixBytes: Int,
    val suffixBytes: Int,
)

/** 按 UTF-8 字节预算保留文本前段，边界落在完整 Unicode 码点上。 */
internal fun truncateHeadByUtf8Bytes(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val prefix = utf8Prefix(text, maxBytes)
    return text.substring(0, prefix.endIndex)
}

private data class Utf8Prefix(
    val endIndex: Int,
    val bytes: Int,
)

private fun utf8Prefix(text: String, maxBytes: Int): Utf8Prefix {
    var endIndex = 0
    var bytes = 0
    while (endIndex < text.length) {
        val current = text[endIndex]
        val step: Int
        val charBytes: Int
        if (current.isHighSurrogate() && endIndex + 1 < text.length && text[endIndex + 1].isLowSurrogate()) {
            step = 2
            charBytes = 4
        } else {
            step = 1
            charBytes = utf8ByteLength(current)
        }
        if (bytes + charBytes > maxBytes) break
        bytes += charBytes
        endIndex += step
    }
    return Utf8Prefix(endIndex, bytes)
}

/** 按 UTF-8 字节预算截取头尾两段，始终对齐 Unicode 码点，不劈断多字节字符或 UTF-16 代理对。 */
private fun splitMiddleByUtf8Bytes(
    text: String,
    leftBudget: Int,
    rightBudget: Int,
): MiddleSplit {
    val prefix = utf8Prefix(text, leftBudget)
    val prefixEnd = prefix.endIndex
    val prefixBytes = prefix.bytes

    var suffixStart = text.length
    var suffixBytes = 0
    while (suffixStart > prefixEnd) {
        val prev = text[suffixStart - 1]
        val step: Int
        val charBytes: Int
        if (prev.isLowSurrogate() && suffixStart - 2 >= prefixEnd && text[suffixStart - 2].isHighSurrogate()) {
            step = 2
            charBytes = 4
        } else {
            step = 1
            charBytes = utf8ByteLength(prev)
        }
        if (suffixBytes + charBytes > rightBudget) break
        suffixBytes += charBytes
        suffixStart -= step
    }

    return MiddleSplit(
        prefix = text.substring(0, prefixEnd),
        middle = text.substring(prefixEnd, suffixStart),
        suffix = text.substring(suffixStart),
        prefixBytes = prefixBytes,
        suffixBytes = suffixBytes,
    )
}

private fun utf8ByteCount(text: String): Int = text.toByteArray(Charsets.UTF_8).size

private fun utf8ByteLength(char: Char): Int = when {
    char.code <= 0x7F -> 1
    char.code <= 0x7FF -> 2
    else -> 3
}

private fun countLines(text: String): Int {
    if (text.isEmpty()) return 0
    return 1 + countNewlines(text)
}

private fun countNewlines(text: String): Int {
    var count = 0
    for (char in text) {
        if (char == '\n') count++
    }
    return count
}

/** 计算被截掉中间段覆盖的 1-based 行号区间；单行文本不额外报行号。 */
private fun formatOmittedLineRange(
    totalLines: Int,
    prefix: String,
    middle: String,
    suffix: String,
): String {
    if (totalLines <= 1 || middle.isEmpty()) return ""
    val prefixNewlines = countNewlines(prefix)
    val suffixNewlines = countNewlines(suffix)
    val startLine = prefixNewlines + if (middle.startsWith('\n')) 2 else 1
    val endLine = totalLines - suffixNewlines - if (middle.endsWith('\n')) 1 else 0
    return when {
        startLine > endLine -> ""
        startLine == endLine -> ", line $startLine"
        else -> ", lines $startLine-$endLine"
    }
}
