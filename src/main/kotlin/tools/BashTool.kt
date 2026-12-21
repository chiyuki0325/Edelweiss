package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.agent.background.ToolOutputProbe
import ink.chyk.edelweiss.agent.background.ToolTaskProgress
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.truncateHeadByUtf8Bytes
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.agent.tool.workToolSchema
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

const val BASH_TOOL_NAME = "bash"

private val bashLogger = LoggerFactory.getLogger("ink.chyk.edelweiss.tools.BashTool")

@Serializable
private data class BashArgs(
    val command: String,
)

/**
 * 在工作区执行 shell 命令的工具，支持超时自动转后台。
 *
 * 位于 [ToolExecutionLane.PARALLEL]，同 step 内的多条命令并发执行；
 * 超过会话配置 `backgroundThresholdSec` 后由框架自动升级为后台任务。
 *
 * 输出由 shell 直接重定向到工作区 `scratchpad` 下的 `.txt` 文件，后台运行期间文件会持续增长。
 * 进程结束后只回读 2 MiB 预览，超限部分交给 [ToolOutputLimiter] 按头尾截断，并复用同一个文件路径提示全文位置。
 */
fun bashTool(
    workspaceRuntime: WorkspaceRuntime,
    outputLimiter: ToolOutputLimiter,
    maxOutputBytes: Int,
): AgentTool = typedTool<BashArgs>(
    name = BASH_TOOL_NAME,
    description =
        "Execute a shell command in the workspace (stdout and stderr combined). " +
            "Short commands return immediately; long-running commands automatically move to the background " +
            "and write output to a text file in the workspace. You will be notified when a background command finishes.",
    parameters = workToolSchema {
        string(
            name = "command",
            description = "The shell command to execute.",
            required = true,
            minLength = 1,
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.FAIL_ON_RECOVERY,
    backgroundable = true,
    defaultIntention = { args -> summarizeCommand(args.command) },
    validate = { args ->
        buildList {
            if (args.command.isBlank()) add("command must not be blank")
        }
    },
    execute = { args ->
        val outputPath = allocateOutputPath(workspaceRuntime)
        // 只有经由 BackgroundTaskManager 执行的调用才带这个上下文元素，前台直跑的调用取到 null
        currentCoroutineContext()[ToolTaskProgress]?.let { progress ->
            progress.setOutputPath { outputPath }
            progress.setLiveSummary { "Command: `${summarizeCommand(args.command)}`" }
            progress.setOutputProbe(WorkspaceOutputFileProbe(workspaceRuntime, outputPath))
        }

        val process = workspaceRuntime.startProcess(
            redirectedCommand(args.command, workspaceRuntime.config.scratchpad, outputPath),
        )
        val currentJob = currentCoroutineContext()[Job]
        // Process.inputStream.read() 是阻塞管道读，单靠线程中断不一定立即返回；
        // 挂在协程取消钩子上强杀进程树，确保 kill_task 或关机时读循环立刻解除阻塞。
        val cancelHook = currentJob?.invokeOnCompletion { cause ->
            if (cause != null) {
                process.kill()
            }
        }
        try {
            val earlyOutput = runInterruptible(Dispatchers.IO) {
                process.output.use { input -> input.readNBytes(EARLY_OUTPUT_CAP_BYTES) }
            }
            val exitCode = process.waitForExit()
            var readError: String? = null
            val outputBytes = try {
                readOutputPreview(workspaceRuntime, outputPath)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                readError = error.message ?: error::class.simpleName
                bashLogger.warn("Failed to read bash output {}: {}", outputPath, readError)
                ByteArray(0)
            }
            ToolOutcome.text(
                text = renderFinalOutput(
                    exitCode = exitCode,
                    earlyOutput = earlyOutput,
                    outputBytes = outputBytes,
                    readError = readError,
                    outputPath = outputPath,
                    maxBytes = maxOutputBytes,
                    outputLimiter = outputLimiter,
                ),
                stillWorking = true,
            )
        } finally {
            cancelHook?.dispose()
            process.kill()
        }
    },
)

/**
 * 把用户脚本接到两条前置命令后面。
 *
 * `exec >... 2>&1` 之后的 stdout/stderr 直接写入文件，多行脚本、heredoc、管道和 `exit` 仍由同一个 bash 原样执行，
 * 真实退出码也直接作为进程退出码返回。`mkdir` 失败时立刻退出，避免后续命令在未重定向的情况下运行。
 */
private fun redirectedCommand(command: String, scratchpad: String, outputPath: String): String = buildString {
    append("mkdir -p -- ")
    append(shellSingleQuote(scratchpad))
    append(" || exit \$?\n")
    append("exec >")
    append(shellSingleQuote(outputPath))
    append(" 2>&1\n")
    append(command)
    if (!command.endsWith('\n')) append('\n')
}

private fun allocateOutputPath(workspaceRuntime: WorkspaceRuntime): String {
    val directory = workspaceRuntime.config.scratchpad.trimEnd('/')
    val fileName = "bash-${UUID.randomUUID().toString().take(8)}.txt"
    return if (directory.isEmpty()) "/$fileName" else "$directory/$fileName"
}

/** POSIX shell 单引号转义：单引号本身写成 `'\''`，其余字符保持原样。 */
private fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

private suspend fun readOutputPreview(workspaceRuntime: WorkspaceRuntime, outputPath: String): ByteArray =
    runInterruptible(Dispatchers.IO) {
        workspaceRuntime.openFile(outputPath).use { input ->
            input.readNBytes(READ_CAP_BYTES + 1)
        }
    }

private suspend fun renderFinalOutput(
    exitCode: Int,
    earlyOutput: ByteArray,
    outputBytes: ByteArray,
    readError: String?,
    outputPath: String,
    maxBytes: Int,
    outputLimiter: ToolOutputLimiter,
): String {
    val header = "exit_code: $exitCode"
    val output = if (outputBytes.isEmpty() && earlyOutput.isNotEmpty()) earlyOutput else outputBytes

    if (outputBytes.size > READ_CAP_BYTES) {
        val notice = "[Output exceeds 2 MiB preview limit; showing head only. Full output: $outputPath]\n"
        val prefix = "$header\n$notice"
        val budget = maxBytes - utf8ByteCount(prefix)
        if (budget <= 0) return truncateHeadByUtf8Bytes(prefix, maxBytes)
        return prefix + truncateHeadByUtf8Bytes(output.toString(Charsets.UTF_8), budget)
    }

    if (output.isEmpty()) {
        val result = if (readError != null) {
            "$header\n[Failed to read command output from $outputPath: $readError]"
        } else {
            header
        }
        return if (utf8ByteCount(result) <= maxBytes) result else truncateHeadByUtf8Bytes(result, maxBytes)
    }

    val body = output.toString(Charsets.UTF_8)
    // limitText 会把 `exit_code` 头之外的预算用于正文，先扣掉头信息，保证外层再次 limitOutcome 时不会再截一次。
    val bodyBudget = maxBytes - utf8ByteCount("$header\n")
    if (bodyBudget <= 0) return truncateHeadByUtf8Bytes("$header\n$body", maxBytes)
    val limited = outputLimiter.limitText(
        toolName = BASH_TOOL_NAME,
        content = body,
        maxBytes = bodyBudget,
        // 仅在真正读到输出文件时复用路径；走 earlyOutput 兜底时文件可能尚未创建
        existingScratchpadPath = outputPath.takeIf { outputBytes.isNotEmpty() },
    )
    return "$header\n$limited"
}

private fun utf8ByteCount(text: String): Int = text.toByteArray(Charsets.UTF_8).size

private const val READ_CAP_BYTES = 2 * 1024 * 1024
private const val EARLY_OUTPUT_CAP_BYTES = 4 * 1024
private const val COMMAND_SUMMARY_MAX_CHARS = 100
private val OUTPUT_PROBE_TIMEOUT = 5.seconds

/** 通过 [WorkspaceRuntime] 探测工作区输出文件的实时字节数与末尾内容，兼容本机与隔离容器工作区。 */
private class WorkspaceOutputFileProbe(
    private val workspaceRuntime: WorkspaceRuntime,
    private val outputPath: String,
) : ToolOutputProbe {
    private val quotedPath = shellSingleQuote(outputPath)

    override suspend fun currentSizeBytes(): Long? {
        val result = workspaceRuntime.exec(
            command = "if [ -f $quotedPath ]; then stat -c %s -- $quotedPath 2>/dev/null || wc -c < $quotedPath; fi",
            timeout = OUTPUT_PROBE_TIMEOUT,
        )
        if (result.exitCode != 0) return null
        return result.output.trim().toLongOrNull()
    }

    override suspend fun readRecentOutput(maxBytes: Int): String? {
        val result = workspaceRuntime.exec(
            command = "if [ -f $quotedPath ]; then tail -c $maxBytes -- $quotedPath; fi",
            timeout = OUTPUT_PROBE_TIMEOUT,
        )
        if (result.exitCode != 0) return null
        // tail -c 按字节切分，开头可能切在多字节 UTF-8 字符中间，去掉前导替换符避免乱码
        return result.output.trimStart('\uFFFD').takeIf { it.isNotBlank() }
    }
}

private fun summarizeCommand(command: String): String {
    val singleLine = command.trim().replace(Regex("\\s+"), " ")
    return if (singleLine.length <= COMMAND_SUMMARY_MAX_CHARS) {
        singleLine
    } else {
        singleLine.take(COMMAND_SUMMARY_MAX_CHARS) + "..."
    }
}
