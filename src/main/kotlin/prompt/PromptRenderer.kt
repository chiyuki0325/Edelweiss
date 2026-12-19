package ink.chyk.edelweiss.prompt

import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.ClasspathLoader
import io.pebbletemplates.pebble.loader.DelegatingLoader
import io.pebbletemplates.pebble.loader.FileLoader
import io.pebbletemplates.pebble.loader.Loader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于 Pebble 的纯文本提示词模板渲染器。
 *
 * 关闭 HTML 自动转义，确保 Markdown 和 `<message>` 等 XML 示例原样输出。
 * 模板查找顺序：本渲染器的 [overrideDir]、classpath 下的 `prompts/`；同名文件由靠前的文件夹覆盖靠后的，
 * 入口模板 `include` 的文件也走同一顺序。每个 chat 通过 [forChat] 取自己的渲染器；
 * 未配置 chat 覆盖文件夹时 [overrideDir] 是工作目录的 `./prompts`。
 */
class PromptRenderer private constructor(
    private val overrideDir: Path?,
) {
    /** 默认引擎：标签后的第一个换行会被吃掉，现有尾部、识图和压缩模板按这个习惯写。 */
    private val engine: PebbleEngine by lazy { buildEngine(newLineTrimming = true) }

    /** 逐字引擎：不做自动换行裁剪，只认模板里显式的 `{%-` / `-%}`；长篇手写提示词用它，源文件长什么样输出就长什么样。 */
    private val verbatimEngine: PebbleEngine by lazy { buildEngine(newLineTrimming = false) }

    private fun buildEngine(newLineTrimming: Boolean): PebbleEngine {
        val fileLoaders = listOfNotNull(overrideDir)
            .filter { Files.isDirectory(it) }
            .map { FileLoader(it.toString()) }
        val classpathLoader = ClasspathLoader().apply { prefix = "prompts/" }
        val loaders: List<Loader<*>> = fileLoaders + classpathLoader
        val loader: Loader<*> = if (loaders.size == 1) loaders.single() else DelegatingLoader(loaders)
        return PebbleEngine.Builder()
            .loader(loader)
            .autoEscaping(false)
            .newLineTrimming(newLineTrimming)
            .build()
    }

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

    companion object {
        private val DEFAULT_OVERRIDE_DIR: Path = Path.of("./prompts").toAbsolutePath().normalize()
        private val renderers = ConcurrentHashMap<Path, PromptRenderer>()

        /** 默认渲染器：覆盖文件夹是工作目录的 `./prompts`。 */
        val default: PromptRenderer get() = forChat(null)

        /** 取某个 chat 的渲染器；[overrideDir] 是相对工作目录的覆盖文件夹，null 时用 `./prompts`。 */
        fun forChat(overrideDir: String?): PromptRenderer {
            val path = overrideDir?.let { Path.of(it) }?.toAbsolutePath()?.normalize()
                ?: DEFAULT_OVERRIDE_DIR
            return renderers.computeIfAbsent(path) { PromptRenderer(it) }
        }
    }
}
