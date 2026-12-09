package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.llm.LlmInputContent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 超长工具输出的落盘抽象。
 *
 * 返回模型可读的路径；返回 null 表示当前环境不支持落盘（例如未配置工作区）。
 * 后续接入隔离工作区时，只需提供写入工作区目录的实现，无需改动 AgentLoop。
 */
fun interface ToolOutputSpillStore {
    suspend fun save(toolName: String, content: String): String?
}

/** 默认把完整工具输出落到宿主机临时目录；文件名取工具名 + 8 位随机短 ID。 */
class FileToolOutputSpillStore(
    private val outputDir: Path = DEFAULT_OUTPUT_DIR,
) : ToolOutputSpillStore {
    override suspend fun save(toolName: String, content: String): String = withContext(Dispatchers.IO) {
        Files.createDirectories(outputDir)
        val safeName = toolName.replace(SAFE_NAME_REGEX, "_").take(48).ifEmpty { "tool" }
        val fileName = "$safeName-${UUID.randomUUID().toString().take(8)}.txt"
        val filePath = outputDir.resolve(fileName)
        Files.writeString(filePath, content, Charsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(filePath, OWNER_READ_WRITE_ONLY)
        }
        filePath.toString()
    }

    companion object {
        val DEFAULT_OUTPUT_DIR: Path = Path.of(
            System.getProperty("java.io.tmpdir"),
            "edelweiss-tool-output",
        )

        private val SAFE_NAME_REGEX = Regex("[^A-Za-z0-9_-]")
        private val OWNER_READ_WRITE_ONLY = PosixFilePermissions.fromString("rw-------")
    }
}

/**
 * 统一限制工具的文本输出字节数，避免单次超长结果撑爆模型上下文。
 *
 * 聊天场景高频触发 web_fetch 等无法靠命令行重定向重跑的工具，因此超限时由框架把完整原文
 * 通过 [spillStore] 落盘保存，并向模型返回「前 50% + 中间省略指标 + 后 50%」的纯文本视图。
 *
 * TODO(bash): 将来写 bash 工具时，输出格式也用纯文本头（如 `exit_code: 0\n...`）而非把整段输出
 * 塞进 JSON 字符串转义，避免模型偶发对已落盘大文件执行 `cat` 时把内容二次转义成单行 JSON。
 */
class ToolOutputLimiter(
    private val spillStore: ToolOutputSpillStore? = FileToolOutputSpillStore(),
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

    suspend fun limitText(
        toolName: String,
        content: String,
        maxBytes: Int,
    ): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val totalBytes = content.toByteArray(Charsets.UTF_8).size
        if (totalBytes <= maxBytes) return content

        val totalLines = countLines(content)
        val leftBudget = maxBytes / 2
        val rightBudget = maxBytes - leftBudget
        val split = splitMiddleByUtf8Bytes(content, leftBudget, rightBudget)
        val omittedBytes = totalBytes - split.prefixBytes - split.suffixBytes

        var savedPath: String? = null
        var saveError: String? = null
        if (spillStore != null) {
            try {
                savedPath = spillStore.save(toolName, content)
            } catch (error: Exception) {
                saveError = error.message ?: error::class.simpleName
            }
        }

        val spillInfo = when {
            savedPath != null -> ". Full output: $savedPath"
            saveError != null -> ". Failed to save full output: $saveError"
            else -> ""
        }
        val lineRange = formatOmittedLineRange(
            totalLines = totalLines,
            prefix = split.prefix,
            middle = split.middle,
            suffix = split.suffix,
        )
        val omittedMarker = "... [$omittedBytes bytes omitted$lineRange] ..."

        return buildString {
            append("[Output truncated: $totalBytes bytes, $totalLines lines (limit: $maxBytes bytes)$spillInfo]\n")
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

    companion object {
        const val DEFAULT_MAX_BYTES = 10_240
    }
}

private data class MiddleSplit(
    val prefix: String,
    val middle: String,
    val suffix: String,
    val prefixBytes: Int,
    val suffixBytes: Int,
)

/** 按 UTF-8 字节预算截取头尾两段，始终对齐 Unicode 码点，不劈断多字节字符或 UTF-16 代理对。 */
private fun splitMiddleByUtf8Bytes(
    text: String,
    leftBudget: Int,
    rightBudget: Int,
): MiddleSplit {
    var prefixEnd = 0
    var prefixBytes = 0
    while (prefixEnd < text.length) {
        val current = text[prefixEnd]
        val step: Int
        val charBytes: Int
        if (current.isHighSurrogate() && prefixEnd + 1 < text.length && text[prefixEnd + 1].isLowSurrogate()) {
            step = 2
            charBytes = 4
        } else {
            step = 1
            charBytes = utf8ByteLength(current)
        }
        if (prefixBytes + charBytes > leftBudget) break
        prefixBytes += charBytes
        prefixEnd += step
    }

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
