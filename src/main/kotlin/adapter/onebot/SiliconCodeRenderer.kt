package ink.chyk.edelweiss.adapter.onebot

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

private const val SILICON_TIMEOUT_MS = 30_000L
private const val SILICON_PROBE_TIMEOUT_MS = 5_000L

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.adapter.onebot.SiliconCodeRenderer")

/**
 * 调用本机 `silicon` CLI 将代码块渲染为 PNG 图片，供 OneBot（QQ）以图片消息发送。
 *
 * 若当前环境未安装 `silicon`，仅在首次调用时打一条告警并返回 `null`，后续直接静默返回 `null` 降级为纯文本；
 * 显式指定 `--font "Noto Sans Mono CJK SC"`，规避 silicon 不会可靠自动回退 CJK 字体的问题
 * （见 https://github.com/Aloxaf/silicon/issues/191）。
 */
internal suspend fun renderCodeBlockWithSilicon(
    code: String,
    language: String? = null,
): ByteArray? = withContext(Dispatchers.IO) {
    if (!runInterruptible { siliconAvailable }) return@withContext null

    val tempDir = Files.createTempDirectory("edelweiss-silicon-")
    val inputPath = tempDir.resolve("input.txt")
    val outputPath = tempDir.resolve("code.png")
    val logPath = tempDir.resolve("silicon.log")
    var process: Process? = null
    try {
        Files.writeString(inputPath, code, Charsets.UTF_8)

        val command = buildList {
            add("silicon")
            add("--output")
            add(outputPath.toString())
            add("--background")
            add("#ffffff")
            add("--pad-horiz")
            add("4")
            add("--pad-vert")
            add("4")
            add("--font")
            add("Noto Sans Mono CJK SC")
            if (!language.isNullOrBlank()) {
                add("--language")
                add(language)
            }
        }

        // 输入与日志都直接重定向到临时目录文件，避免大代码块或异常退出时的管道阻塞
        val started = ProcessBuilder(command)
            .redirectInput(inputPath.toFile())
            .redirectErrorStream(true)
            .redirectOutput(logPath.toFile())
            .start()
        process = started

        val finished = runInterruptible {
            started.waitFor(SILICON_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        if (!finished) {
            started.destroyForcibly()
            started.waitFor(2, TimeUnit.SECONDS)
            throw IOException("silicon timed out after ${SILICON_TIMEOUT_MS}ms")
        }

        val logOutput = if (Files.isRegularFile(logPath)) {
            Files.readString(logPath, Charsets.UTF_8).trim().take(2_000)
        } else {
            ""
        }
        val exitCode = started.exitValue()
        if (exitCode != 0) {
            throw IOException("silicon failed: ${logOutput.ifEmpty { "exit code $exitCode" }}")
        }

        if (!Files.isRegularFile(outputPath)) {
            val detail = if (logOutput.isNotEmpty()) ": $logOutput" else ""
            throw IOException("silicon did not produce output image$detail")
        }
        val bytes = Files.readAllBytes(outputPath)
        if (bytes.isEmpty()) {
            throw IOException("silicon produced an empty image")
        }
        bytes
    } catch (error: CancellationException) {
        process?.destroyForcibly()
        throw error
    } finally {
        process?.let { if (it.isAlive) it.destroyForcibly() }
        tempDir.toFile().deleteRecursively()
    }
}

/**
 * 整个进程生命周期内只探测一次 `silicon` 是否可用，避免未安装时每条代码块消息都反复拉起失败进程和刷告警。
 */
private val siliconAvailable: Boolean by lazy {
    val available = probeSilicon()
    if (!available) {
        logger.warn("silicon CLI is not available; OneBot code blocks will fall back to plain text")
    }
    available
}

private fun probeSilicon(): Boolean {
    var process: Process? = null
    return try {
        val started = ProcessBuilder("silicon", "--version")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        process = started
        val finished = started.waitFor(SILICON_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            started.destroyForcibly()
            false
        } else {
            started.exitValue() == 0
        }
    } catch (_: IOException) {
        false
    } catch (error: InterruptedException) {
        process?.destroyForcibly()
        Thread.currentThread().interrupt()
        throw error
    }
}