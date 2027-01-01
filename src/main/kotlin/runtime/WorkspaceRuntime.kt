package ink.chyk.edelweiss.runtime

import ink.chyk.edelweiss.config.RuntimeConfig
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 一次同步 shell 执行的结果。 */
data class WorkspaceExecResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
    val outputCapped: Boolean = false,
)

/**
 * 工作区里正在运行的长时进程句柄，供后台任务管理器流式读取输出与终止。
 *
 * [output] 默认合并 stdout 与 stderr；读取二进制流时可关闭合并。
 */
class WorkspaceProcess internal constructor(
    private val process: Process,
) : AutoCloseable {
    val output: InputStream get() = process.inputStream

    val isAlive: Boolean get() = process.isAlive

    suspend fun waitForExit(): Int = runInterruptible(Dispatchers.IO) {
        process.waitFor()
    }

    fun kill() {
        destroyProcessTree(process)
    }

    override fun close() = kill()
}

class WorkspaceIoException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * 基于命令前缀数组的工作区运行时，统一封装命令执行与文件读写。
 *
 * `shell`、`readFile`、`writeFile` 均为独立参数数组，目标命令或文件路径作为最后一个参数追加，
 * 避免经过额外 shell 拼接；既可用于本机环境，也可通过 `docker exec` / `ssh` 指向隔离工作区。
 */
class WorkspaceRuntime(
    val config: RuntimeConfig,
) {
    /**
     * 在工作区同步执行一条命令，`stdout` 与 `stderr` 合并采集。
     *
     * 为避免失控命令（如死循环打印）把进程堆打爆，内部按 [MAX_EXEC_CAPTURE_BYTES] 做采集上限保护；
     * 超时或协程取消时强杀整个子进程树。
     */
    suspend fun exec(
        command: String,
        timeout: Duration,
    ): WorkspaceExecResult {
        require(timeout.isPositive()) { "exec timeout must be positive" }
        return withContext(Dispatchers.IO) {
            val process = ProcessBuilder(config.shell + command)
                .redirectErrorStream(true)
                .start()
            // 同步命令不接收交互输入，立刻关掉 stdin 避免子进程挂起等输入
            runCatching { process.outputStream.close() }

            try {
                coroutineScope {
                    val captured = async {
                        runInterruptible { captureOutput(process, MAX_EXEC_CAPTURE_BYTES) }
                    }
                    val exitedInTime = withTimeoutOrNull(timeout) {
                        runInterruptible { process.waitFor() }
                        true
                    } ?: false

                    if (!exitedInTime) {
                        destroyProcessTree(process)
                    }
                    val (bytes, capped) = captured.await()
                    val exitCode = if (exitedInTime) process.exitValue() else TIMEOUT_EXIT_CODE
                    WorkspaceExecResult(
                        exitCode = exitCode,
                        output = bytes.toString(Charsets.UTF_8),
                        timedOut = !exitedInTime,
                        outputCapped = capped,
                    )
                }
            } catch (error: CancellationException) {
                destroyProcessTree(process)
                throw error
            } catch (error: Throwable) {
                destroyProcessTree(process)
                throw error
            }
        }
    }

    /** 启动一条长时命令并立即返回进程句柄，由调用方负责流式消费输出和回收。 */
    fun startProcess(command: String, mergeStderr: Boolean = true): WorkspaceProcess {
        val process = ProcessBuilder(config.shell + command)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectErrorStream(mergeStderr)
            .start()
        runCatching { process.outputStream.close() }
        return WorkspaceProcess(process)
    }

    /**
     * 以流的方式打开工作区文件，供附件上传等场景直接流式读取。
     *
     * 读到 EOF 时会校验 `readFile` 子进程退出码，非 0 时抛 [WorkspaceIoException]；
     * 调用方提前 `close()` 会顺手终止子进程树。
     */
    fun openFile(path: String): InputStream {
        require(path.isNotBlank()) { "Workspace file path must not be blank" }
        val process = ProcessBuilder(config.readFile + path).start()
        runCatching { process.outputStream.close() }
        return ProcessStdoutInputStream(process, path)
    }

    /** 读取工作区文件的全部字节，供识图等需要完整内容的场景使用。 */
    suspend fun readFile(path: String): ByteArray = withContext(Dispatchers.IO) {
        openFile(path).use { it.readBytes() }
    }

    /** 将字节写入工作区指定路径；父目录由 `writeFile` 命令按需创建。 */
    suspend fun writeFile(
        path: String,
        bytes: ByteArray,
        timeout: Duration = DEFAULT_IO_TIMEOUT,
    ) = writeFile(path, timeout) { it.write(bytes) }

    internal suspend fun writeFile(
        path: String,
        timeout: Duration = DEFAULT_IO_TIMEOUT,
        write: (OutputStream) -> Unit,
    ) {
        require(path.isNotBlank()) { "Workspace file path must not be blank" }
        require(timeout.isPositive()) { "writeFile timeout must be positive" }

        withContext(Dispatchers.IO) {
            val process = ProcessBuilder(config.writeFile + path)
                .redirectErrorStream(true)
                .start()
            try {
                coroutineScope {
                    val outputDeferred = async {
                        runInterruptible { process.inputStream.use { it.readNBytes(MAX_ERROR_BYTES) } }
                    }
                    val writeResult = withTimeoutOrNull(timeout) {
                        runInterruptible {
                            process.outputStream.use { out ->
                                write(out)
                                out.flush()
                            }
                            process.waitFor()
                        }
                    }
                    if (writeResult == null) {
                        destroyProcessTree(process)
                        outputDeferred.cancel()
                        throw WorkspaceIoException("Timed out writing workspace file '$path' after $timeout")
                    }
                    val detail = outputDeferred.await().toString(Charsets.UTF_8).trim()
                    if (writeResult != 0) {
                        val suffix = if (detail.isNotEmpty()) ": $detail" else ""
                        throw WorkspaceIoException("Failed to write workspace file '$path' (exit $writeResult)$suffix")
                    }
                }
            } catch (error: CancellationException) {
                destroyProcessTree(process)
                throw error
            } catch (error: WorkspaceIoException) {
                destroyProcessTree(process)
                throw error
            } catch (error: Exception) {
                destroyProcessTree(process)
                throw WorkspaceIoException(
                    "Failed to write workspace file '$path': ${error.message ?: error::class.simpleName}",
                    error,
                )
            }
        }
    }

    companion object {
        /** 同步 `exec` 内部采集保护上限（2 MiB），防止失控命令输出无限增长导致 OOM。 */
        private const val MAX_EXEC_CAPTURE_BYTES = 2 * 1024 * 1024
        private const val MAX_ERROR_BYTES = 4 * 1024
        private const val TIMEOUT_EXIT_CODE = -1
        val DEFAULT_IO_TIMEOUT: Duration = 60.seconds
    }
}

private fun captureOutput(process: Process, maxBytes: Int): Pair<ByteArray, Boolean> {
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    var capped = false
    try {
        process.inputStream.use { input ->
            while (true) {
                val read = input.read(chunk)
                if (read == -1) break
                val remaining = maxBytes - buffer.size()
                if (remaining > 0) {
                    buffer.write(chunk, 0, minOf(read, remaining))
                }
                if (buffer.size() >= maxBytes && read > remaining) {
                    capped = true
                    destroyProcessTree(process)
                    break
                }
            }
        }
    } catch (_: IOException) {
        // 超时或主动终止子进程时管道关闭会抛 IOException，直接保留已采集内容
    }
    return buffer.toByteArray() to capped
}

internal fun destroyProcessTree(process: Process) {
    runCatching {
        process.descendants().forEach { child ->
            runCatching { child.destroyForcibly() }
        }
    }
    runCatching { process.destroyForcibly() }
}

/**
 * 包装 `readFile` 子进程的 stdout：读到 EOF 时校验退出码，避免静默返回 0 字节；
 * 提前关闭流时回收子进程树。
 */
private class ProcessStdoutInputStream(
    private val process: Process,
    private val path: String,
) : FilterInputStream(process.inputStream) {
    private val verified = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    override fun read(): Int {
        val value = super.read()
        if (value == -1) verifyExitStatus()
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = super.read(b, off, len)
        if (count == -1) verifyExitStatus()
        return count
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            super.close()
        } finally {
            runCatching { process.errorStream.close() }
            if (process.isAlive) {
                destroyProcessTree(process)
            }
        }
    }

    private fun verifyExitStatus() {
        if (!verified.compareAndSet(false, true)) return
        val stderr = runCatching {
            process.errorStream.use { it.readNBytes(4 * 1024).toString(Charsets.UTF_8).trim() }
        }.getOrDefault("")

        val exited = try {
            process.waitFor(EXIT_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            destroyProcessTree(process)
            throw WorkspaceIoException("Interrupted while reading workspace file '$path'", error)
        }
        if (!exited) {
            destroyProcessTree(process)
            throw WorkspaceIoException("Timed out waiting for workspace file reader for '$path'")
        }
        val code = process.exitValue()
        if (code != 0) {
            val suffix = if (stderr.isNotEmpty()) ": $stderr" else ""
            throw WorkspaceIoException("Failed to read workspace file '$path' (exit $code)$suffix")
        }
    }

    private companion object {
        const val EXIT_WAIT_SECONDS = 5L
    }
}
