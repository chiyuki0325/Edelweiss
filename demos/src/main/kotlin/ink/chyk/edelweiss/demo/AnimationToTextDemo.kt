package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.persistence.AgentCompactionRepository
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.openDatabase
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import ink.chyk.edelweiss.media.FrameExtractor
import ink.chyk.edelweiss.media.ImagePreprocessor
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.media.VisionAgentRunner
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository
import ink.chyk.edelweiss.media.visionAgentId
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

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
    val config = AppConfig.load()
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

    llmHttpClient().use { httpClient ->
        val database = openDatabase(DEMO_DATABASE_PATH)
        val sequences = SequenceRepository(database)
        val llm = LlmApi.from(config.models.getValue(modelName), SseHttpTransport(httpClient))
        AgentRegistry(
            llms = mapOf(modelName to llm),
            stepRepository = AgentStepRepository(database),
            progressRepository = AgentProgressRepository(database, sequences),
            compactionRepository = AgentCompactionRepository(database),
            sequencer = sequences,
        ).use { agentRegistry ->
            val describer = MediaDescriber(
                visionAgentRunner = VisionAgentRunner(agentRegistry),
                descriptions = MediaDescriptionRepository(database),
            )
            println("animation: $filePath (${bytes.size} bytes, mime=${mimeType ?: "unknown"})")
            println("model: $modelName (${config.models.getValue(modelName).model}), maxFrames: $maxFrames")

            val result = describer.describeAnimation(
                model = modelName,
                chatId = "demo",
                agentId = visionAgentId("demo", "animation_$sha256"),
                retain = false,
                mimeType = mimeType,
                maxFrames = maxFrames,
                framePixelBudget = framePixelBudget,
                cacheKey = "animation_$sha256",
                bytes = bytes,
            )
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
