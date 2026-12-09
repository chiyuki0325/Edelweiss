package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentConfiguration
import ink.chyk.edelweiss.config.AppConfigLoader
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.DatabaseConfiguration
import ink.chyk.edelweiss.llm.LlmConfiguration
import ink.chyk.edelweiss.media.FrameExtractor
import ink.chyk.edelweiss.media.ImagePreprocessor
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaConfiguration
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.prompt.PromptConfiguration
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.springframework.context.annotation.AnnotationConfigApplicationContext

/**
 * 传入本地动图/视频/TGS 贴纸，经抽帧预处理 + Pebble 中文提示词 + 临时普通 Agent 生成文字描述。
 *
 * 运行方式：
 * `./gradlew :demos:animationToText --args="/path/to/anim.gif"`
 * 可通过 `EDELWEISS_DEMO_MODEL` 指定模型名、`EDELWEISS_DEMO_MAX_FRAMES` 指定最大帧数。
 */
fun main(args: Array<String>) = runBlocking {
    val filePathArg = args.firstOrNull()?.takeIf { it.isNotBlank() }
        ?: System.getenv("EDELWEISS_DEMO_ANIMATION")?.takeIf { it.isNotBlank() }
        ?: error("请传入动图/视频路径：./gradlew :demos:animationToText --args=\"/path/to/anim.gif\"")
    val config = AppConfigLoader.load()
    val animationConfig = config.chats.values.firstNotNullOfOrNull { it.animationToText }
    val maxFrames = System.getenv("EDELWEISS_DEMO_MAX_FRAMES")?.toIntOrNull()
        ?: animationConfig?.maxFrames
        ?: FrameExtractor.DEFAULT_MAX_FRAMES
    val framePixelBudget = if (animationConfig != null) {
        animationConfig.framePixelBudget
    } else {
        ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET
    }

    val filePath = Path.of(filePathArg)
    require(Files.isRegularFile(filePath)) { "找不到文件：$filePath" }
    val bytes = Files.readAllBytes(filePath)
    val mimeType = Files.probeContentType(filePath)
    val sha256 = MediaCache.sha256(bytes)

    val modelName = System.getenv("EDELWEISS_DEMO_MODEL")?.takeIf { it.isNotBlank() }
        ?: animationConfig?.model
        ?: config.chats.values.firstNotNullOfOrNull { it.imageToText?.model }
        ?: "vision".takeIf { it in config.models }
        ?: error("config.yaml 里未找到视觉模型；请配置 models.entries.vision 或指定 EDELWEISS_DEMO_MODEL")
    require(modelName in config.models) {
        "config.yaml 里没有模型 '$modelName'"
    }

    AnnotationConfigApplicationContext().use { context ->
        context.beanFactory.registerSingleton(
            "appConfig",
            config.copy(database = DatabaseConfig(path = DEMO_DATABASE_PATH)),
        )
        context.register(
            LlmConfiguration::class.java,
            DatabaseConfiguration::class.java,
            AgentConfiguration::class.java,
            PromptConfiguration::class.java,
            MediaConfiguration::class.java,
        )
        context.refresh()

        val describer = context.getBean(MediaDescriber::class.java)
        println("animation: $filePath (${bytes.size} bytes, mime=${mimeType ?: "unknown"})")
        println("model: $modelName (${config.models.getValue(modelName).model}), maxFrames: $maxFrames")

        val result = describer.describeAnimation(
            model = modelName,
            mimeType = mimeType,
            maxFrames = maxFrames,
            framePixelBudget = framePixelBudget,
            cacheKey = "animation_$sha256",
            bytes = bytes,
        )
        if (result == null) {
            println("未生成描述（详见日志）")
        } else {
            println("sha256: $sha256, fromCache: ${result.fromCache}")
            if (result.frameCount != null) {
                println("frames: ${result.frameCount}, durationSec: ${result.durationSec}")
            }
            println("--- description ---")
            println(result.text)
        }
    }
}

private const val DEMO_DATABASE_PATH = "./data/image-to-text-demo.db"
