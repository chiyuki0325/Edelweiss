package ink.chyk.edelweiss.history

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** 从 classpath 取出当前平台的 SQLite 原生扩展，供 `load_extension` 加载。 */
object NativeSqliteExtension {
    private val cached = AtomicReference<Path?>()

    @Synchronized
    fun libraryPath(): Path {
        cached.get()?.let { if (Files.isRegularFile(it)) return it }
        val platform = platformName()
        val resource = "/native/$platform/libedelweiss_sqlite_ext.so"
        val stream = NativeSqliteExtension::class.java.getResourceAsStream(resource)
            ?: error("Missing native SQLite extension: $resource")
        val directory = Files.createTempDirectory("edelweiss-native-")
        val target = directory.resolve("libedelweiss_sqlite_ext.so")
        stream.use { input -> Files.copy(input, target) }
        directory.toFile().deleteOnExit()
        target.toFile().deleteOnExit()
        cached.set(target)
        return target
    }

    private fun platformName(): String {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val osName = when {
            os.startsWith("Linux", ignoreCase = true) -> "linux"
            else -> error("Unsupported OS for native SQLite extension: $os")
        }
        val archName = when (arch) {
            "x86_64", "amd64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> error("Unsupported arch for native SQLite extension: $arch")
        }
        return "$osName-$archName"
    }
}
