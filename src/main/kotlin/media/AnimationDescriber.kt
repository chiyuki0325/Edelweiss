package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.util.Locale
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant

/** 单次动图/视频描述结果。 */
data class AnimationDescription(
    val mediaId: MediaId,
    val text: String,
    val frameCount: Int,
    val durationSec: Double?,
)

/**
 * 动图/视频描述入口：将原始字节写入全局 [MediaCache]，经 [FrameExtractor] 抽帧后，
 * 通过临时普通 [Agent] 调用视觉模型生成文字描述。
 *
 * 与 [ImageDescriber] 保持同一原则：复用普通 [Agent]，不引入视觉专用子类。
 */
class AnimationDescriber(
    private val agentRegistry: AgentRegistry,
    private val mediaCache: MediaCache,
    private val promptRenderer: PromptRenderer,
    private val frameExtractor: FrameExtractor = FrameExtractor(),
    private val clock: Clock = Clock.System,
) {
    suspend fun describe(
        bytes: ByteArray,
        model: String,
        mimeType: String? = null,
        maxFrames: Int = FrameExtractor.DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
    ): AnimationDescription? {
        val mediaId = mediaCache.put(bytes, mimeType)
        val extracted = frameExtractor.extract(
            bytes = bytes,
            mimeType = mimeType,
            maxFrames = maxFrames,
            framePixelBudget = framePixelBudget,
        )

        val formattedDuration = extracted.durationSec?.let { formatSeconds(it) }
        val formattedTimestamps = extracted.frameTimestampsSec
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { "${formatSeconds(it)}s" }

        val systemPrompt = promptRenderer.render(
            SYSTEM_PROMPT_TEMPLATE,
            mapOf(
                "frameCount" to extracted.frames.size,
                "duration" to formattedDuration,
                "frameTimestamps" to formattedTimestamps,
            ),
        )

        val content = buildList<LlmInputContent>(extracted.frames.size + 1) {
            add(LlmInputContent.Text("请描述这段动图。"))
            for (frame in extracted.frames) {
                add(LlmInputContent.Image(url = frame.toDataUrl(), detail = ImageDetail.LOW))
            }
        }
        val entry = AnimationPromptEntry(at = clock.now(), content = content)

        val agentId = "media:animation:${UUID.randomUUID()}"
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

        return AnimationDescription(
            mediaId = mediaId,
            text = text,
            frameCount = extracted.frames.size,
            durationSec = extracted.durationSec,
        )
    }

    private fun formatSeconds(seconds: Double): String =
        String.format(Locale.US, "%.1f", seconds)

    private class AnimationPromptEntry(
        override val at: Instant,
        private val content: List<LlmInputContent>,
    ) : TimedEntry {
        override fun toMessages(): List<LlmMessage> = listOf(LlmMessage.User(content))
    }

    companion object {
        const val SYSTEM_PROMPT_TEMPLATE = "animation-to-text-system.peb.md"
    }
}
