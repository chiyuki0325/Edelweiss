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
 * 默认从 classpath 下的 `prompts/` 读取内置模板；若工作目录存在 `./prompts`，
 * 同名文件优先覆盖内置模板，方便运行期直接调整人设或系统提示词。
 */
object PromptRenderer {
    private val overrideDir: Path = Path.of("./prompts")

    private val loader: Loader<*> by lazy {
        val classpathLoader = ClasspathLoader().apply {
            prefix = "prompts/"
        }
        if (Files.isDirectory(overrideDir)) {
            val fileLoader = FileLoader(overrideDir.toAbsolutePath().normalize().toString())
            DelegatingLoader(listOf(fileLoader, classpathLoader))
        } else {
            classpathLoader
        }
    }

    /** 默认引擎：标签后的第一个换行会被吃掉，现有尾部、识图和压缩模板按这个习惯写。 */
    private val engine: PebbleEngine by lazy { buildEngine(newLineTrimming = true) }

    /** 逐字引擎：不做自动换行裁剪，只认模板里显式的 `{%-` / `-%}`；长篇手写提示词用它，源文件长什么样输出就长什么样。 */
    private val verbatimEngine: PebbleEngine by lazy { buildEngine(newLineTrimming = false) }

    private fun buildEngine(newLineTrimming: Boolean): PebbleEngine = PebbleEngine.Builder()
        .loader(loader)
        .autoEscaping(false)
        .newLineTrimming(newLineTrimming)
        .build()

    fun render(
        templateName: String,
        variables: Map<String, Any?> = emptyMap(),
    ): String = render(engine, templateName, variables)

    /** 用逐字引擎渲染，见 [verbatimEngine]。 */
    fun renderVerbatim(
        templateName: String,
        variables: Map<String, Any?> = emptyMap(),
    ): String = render(verbatimEngine, templateName, variables)

    private fun render(
        engine: PebbleEngine,
        templateName: String,
        variables: Map<String, Any?>,
    ): String {
        val writer = StringWriter()
        engine.getTemplate(templateName).evaluate(writer, variables)
        return writer.toString().trim()
    }
}
