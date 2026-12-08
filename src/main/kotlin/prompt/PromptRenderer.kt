package ink.chyk.edelweiss.prompt

import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.ClasspathLoader
import io.pebbletemplates.pebble.loader.DelegatingLoader
import io.pebbletemplates.pebble.loader.FileLoader
import io.pebbletemplates.pebble.loader.Loader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path

/**
 * 基于 Pebble 的纯文本提示词模板渲染器。
 *
 * 关闭 HTML 自动转义，确保 Markdown 和 `<message>` 等 XML 示例原样输出。
 * 默认从 classpath 下的 `prompts/` 读取内置模板；若工作目录存在 [overrideDir]，
 * 同名文件优先覆盖内置模板，方便运行期直接调整人设或系统提示词。
 */
class PromptRenderer(
    overrideDir: Path? = Path.of("./prompts"),
) {
    private val engine: PebbleEngine

    init {
        val classpathLoader = ClasspathLoader().apply {
            prefix = "prompts/"
        }
        val loader: Loader<*> = if (overrideDir != null && Files.isDirectory(overrideDir)) {
            val fileLoader = FileLoader(overrideDir.toAbsolutePath().normalize().toString())
            DelegatingLoader(listOf(fileLoader, classpathLoader))
        } else {
            classpathLoader
        }
        engine = PebbleEngine.Builder()
            .loader(loader)
            .autoEscaping(false)
            .build()
    }

    fun render(
        templateName: String,
        variables: Map<String, Any?> = emptyMap(),
    ): String {
        val writer = StringWriter()
        engine.getTemplate(templateName).evaluate(writer, variables)
        return writer.toString().trim()
    }
}
