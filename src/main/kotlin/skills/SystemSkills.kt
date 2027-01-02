package ink.chyk.edelweiss.skills

import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

private const val ROOT = ".edelweiss/skills"
private const val MARKER = ".marker"
private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.skills.SystemSkills")
private val installLock = Mutex()

private val bundle by lazy {
    val bytes = checkNotNull(SkillCatalog::class.java.getResourceAsStream("/system-skills.zip")) {
        "Missing system-skills.zip"
    }.use { it.readBytes() }
    SystemSkills(bytes)
}

internal suspend fun installSystemSkills(runtime: WorkspaceRuntime): String? = try {
    bundle.install(runtime)
    ROOT
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    logger.warn("Could not install bundled skills in the workspace", error)
    null
}

internal class SystemSkills(archive: ByteArray) {
    private val fingerprint = MessageDigest.getInstance("SHA-256").digest(archive).toHexString()

    private val files = buildMap {
        ZipInputStream(archive.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                require(entry.name.split('/').none { it.isEmpty() || it == ".." || it == "." })
                put(entry.name, zip.readBytes())
            }
        }
    }

    private fun checkFiles(root: String) = files.keys.joinToString(" && ") {
        "test -f " + shellSingleQuote("$root/$it")
    }

    suspend fun install(runtime: WorkspaceRuntime) = installLock.withLock {
        val stage = ".edelweiss/.skills-${UUID.randomUUID()}"
        val status = runtime.command("""
            set -e
            if [ -L .edelweiss ] || [ -L $ROOT ]; then echo "Refusing a symlinked system skills directory"; exit 1; fi
            if [ -e $ROOT ] && [ ! -f $ROOT/$MARKER ]; then echo "Unmanaged directory: $ROOT"; exit 1; fi
            if [ -f $ROOT/$MARKER ] && [ "$(cat $ROOT/$MARKER)" = "$fingerprint" ] && ${checkFiles(ROOT)}; then
                echo current
                exit 0
            fi
            mkdir -p .edelweiss
            mkdir $stage
        """.trimIndent())
        if (status == "current") return@withLock

        try {
            for ((path, bytes) in files) runtime.writeFile("$stage/$path", bytes)
            runtime.command("""
                set -e
                ${checkFiles(stage)} || { echo "Incomplete system skills in $stage"; exit 1; }
                echo "$fingerprint" > $stage/$MARKER
                if [ -d $ROOT ]; then mv $ROOT $stage.old; fi
                if ! mv $stage $ROOT; then
                    if [ -d $stage.old ]; then mv $stage.old $ROOT; fi
                    exit 1
                fi
                rm -rf $stage.old
            """.trimIndent())
        } catch (error: Exception) {
            withContext(NonCancellable) {
                runCatching { runtime.command("rm -rf $stage") }.onFailure(error::addSuppressed)
            }
            throw error
        }
    }
}

private suspend fun WorkspaceRuntime.command(command: String): String {
    val result = exec(command, 30.seconds)
    check(result.exitCode == 0 && !result.outputCapped && !result.timedOut) {
        "System skills command failed (exit ${result.exitCode}): ${result.output.trim()}"
    }
    return result.output.trim()
}
