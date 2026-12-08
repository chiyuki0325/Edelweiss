package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 单次识图结果，携带内容寻址的 [mediaId] 与视觉模型产出的文字描述。 */
data class ImageDescription(
    val mediaId: MediaId,
    val text: String,
    val width: Int,
    val height: Int,
)

/**
 * 识图入口：将原始图片写入全局 [MediaCache]，预处理后通过临时普通 [Agent] 调用视觉模型生成文字描述。
 *
 * 识图复用同一套 [AgentRegistry] + [Agent] + [TemporaryStepJournal]，不引入视觉专用子类。
 */
class ImageDescriber(
    private val agentRegistry: AgentRegistry,
    private val mediaCache: MediaCache,
    private val promptRenderer: PromptRenderer,
    private val clock: Clock = Clock.System,
) {
    suspend fun describe(
        bytes: ByteArray,
        model: String,
        mimeType: String? = null,
        detail: ImageDetail = ImageDetail.LOW,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
    ): ImageDescription? {
        val mediaId = mediaCache.put(bytes, mimeType)
        val prepared = withContext(Dispatchers.Default) {
            ImagePreprocessor.prepareForVision(bytes, pixelBudget)
        }

        val detailKey = when (detail) {
            ImageDetail.HIGH -> "high"
            ImageDetail.LOW -> "low"
        }
        val systemPrompt = promptRenderer.render(
            SYSTEM_PROMPT_TEMPLATE,
            mapOf("detail" to detailKey),
        )
        val entry = ImagePromptEntry(
            at = clock.now(),
            content = listOf(
                LlmInputContent.Text("请描述这张图片。"),
                LlmInputContent.Image(url = prepared.toDataUrl(), detail = detail),
            ),
        )

        val agentId = "media:image:${UUID.randomUUID()}"
        val agent = agentRegistry.getOrCreate(agentId) {
            AgentSpec(
                model = model,
                systemPrompt = { systemPrompt },
                externalTimelines = listOf { listOf(entry) },
                tools = emptyList(),
                maxSteps = 1,
                evictable = true,
                persistJournal = false,
            )
        }
        val assistant = try {
            agent.runAndAwait()
        } finally {
            agentRegistry.remove(agentId)
        }

        val text = assistant?.content
            ?.filterIsInstance<LlmOutputContent.Text>()
            ?.joinToString("") { it.text }
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return null

        return ImageDescription(
            mediaId = mediaId,
            text = text,
            width = prepared.width,
            height = prepared.height,
        )
    }

    private class ImagePromptEntry(
        override val at: Instant,
        private val content: List<LlmInputContent>,
    ) : TimedEntry {
        override fun toMessages(): List<LlmMessage> = listOf(LlmMessage.User(content))
    }

    companion object {
        const val SYSTEM_PROMPT_TEMPLATE = "image-to-text-system.peb.md"
    }
}
