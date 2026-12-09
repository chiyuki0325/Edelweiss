package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentConfiguration
import ink.chyk.edelweiss.config.AppConfigLoader
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.DatabaseConfiguration
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmConfiguration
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
 * 传入一张本地图片，经 Skiko 预处理 + Pebble 系统提示词 + 临时普通 Agent 生成文字描述。
 *
 * 运行方式：
 * `./gradlew :demos:imageToText --args="/path/to/image.png"`
 * 可通过 `EDELWEISS_DEMO_MODEL` 指定模型名、`EDELWEISS_DEMO_DETAIL=high` 切高细节模式。
 */
fun main(args: Array<String>) = runBlocking {
    val imagePathArg = args.firstOrNull()?.takeIf { it.isNotBlank() }
        ?: System.getenv("EDELWEISS_DEMO_IMAGE")?.takeIf { it.isNotBlank() }
        ?: error("请传入图片路径：./gradlew :demos:imageToText --args=\"/path/to/image.png\"")
    val detail = if (System.getenv("EDELWEISS_DEMO_DETAIL").equals("high", ignoreCase = true)) {
        ImageDetail.HIGH
    } else {
        ImageDetail.LOW
    }

    val imagePath = Path.of(imagePathArg)
    require(Files.isRegularFile(imagePath)) { "找不到图片文件：$imagePath" }
    val bytes = Files.readAllBytes(imagePath)
    val mimeType = Files.probeContentType(imagePath)
    val sha256 = MediaCache.sha256(bytes)

    val config = AppConfigLoader.load()
    val imageConfig = config.chats.values.firstNotNullOfOrNull { it.imageToText }
    val modelName = System.getenv("EDELWEISS_DEMO_MODEL")?.takeIf { it.isNotBlank() }
        ?: imageConfig?.model
        ?: "vision".takeIf { it in config.models }
        ?: error("config.yaml 里未找到视觉模型；请配置 models.entries.vision 或指定 EDELWEISS_DEMO_MODEL")
    require(modelName in config.models) {
        "config.yaml 里没有模型 '$modelName'"
    }
    val pixelBudget = if (imageConfig != null) imageConfig.pixelBudget else ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET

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
        println("image: $imagePath (${bytes.size} bytes, mime=${mimeType ?: "unknown"})")
        println("model: $modelName (${config.models.getValue(modelName).model}), detail: $detail")

        val result = describer.describeImage(
            model = modelName,
            detail = detail,
            pixelBudget = pixelBudget,
            cacheKey = "img_$sha256",
            bytes = bytes,
        )
        if (result == null) {
            println("未生成描述（详见日志）")
        } else {
            println("sha256: $sha256, fromCache: ${result.fromCache}")
            if (result.width != null && result.height != null) {
                println("preparedSize: ${result.width}x${result.height}")
            }
            println("--- description ---")
            println(result.text)
        }
    }
}

private const val DEMO_DATABASE_PATH = "./data/image-to-text-demo.db"
