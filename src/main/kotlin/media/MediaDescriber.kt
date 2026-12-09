package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.TimedEntry
import ink.chyk.edelweiss.database.repos.MediaDescriptionRepository
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 单次视觉转文字结果，覆盖静图、动图、贴纸与 Custom Emoji。 */
data class MediaDescription(
    val text: String,
    val stickerSetName: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameCount: Int? = null,
    val durationSec: Double? = null,
    val fromCache: Boolean = false,
)

/**
 * 统一的媒体视觉转文字入口，覆盖普通静图/动图、静态/动态贴纸与静态/动态 Custom Emoji。
 *
 * 静图经 [ImagePreprocessor] 预处理，动图/视频/`.tgs` 经 [FrameExtractor] 抽帧，两者共用同一套
 * [MediaDescriptionRepository] 永久描述缓存、内存并发去重（`inflight`）与临时普通 [Agent] 调度。
 * 当静图以 [ImageDetail.HIGH] 精读时跳过描述缓存读写，始终重新生成详尽描述。
 */
class MediaDescriber(
    private val agentRegistry: AgentRegistry,
    private val promptRenderer: PromptRenderer,
    private val descriptions: MediaDescriptionRepository,
    private val frameExtractor: FrameExtractor = FrameExtractor(),
    private val clock: Clock = Clock.System,
) {
    enum class ImageScene(
        val templateName: String,
        internal val userPrompt: String,
        internal val agentTag: String,
    ) {
        IMAGE(
            templateName = IMAGE_PROMPT_TEMPLATE,
            userPrompt = "请描述这张图片。",
            agentTag = "image",
        ),
        STICKER(
            templateName = STATIC_STICKER_PROMPT_TEMPLATE,
            userPrompt = "请描述这张贴纸。",
            agentTag = "sticker",
        ),
        CUSTOM_EMOJI(
            templateName = STATIC_EMOJI_PROMPT_TEMPLATE,
            userPrompt = "请描述这个表情。",
            agentTag = "emoji",
        ),
    }

    enum class AnimationScene(
        val templateName: String,
        internal val userPrompt: String,
        internal val agentTag: String,
    ) {
        ANIMATION(
            templateName = ANIMATION_PROMPT_TEMPLATE,
            userPrompt = "请描述这段动图。",
            agentTag = "animation",
        ),
        STICKER(
            templateName = ANIMATED_STICKER_PROMPT_TEMPLATE,
            userPrompt = "请描述这张动态贴纸。",
            agentTag = "animated-sticker",
        ),
        CUSTOM_EMOJI(
            templateName = ANIMATED_EMOJI_PROMPT_TEMPLATE,
            userPrompt = "请描述这个动态表情。",
            agentTag = "animated-emoji",
        ),
    }

    private val inflight = ConcurrentHashMap<String, CompletableDeferred<MediaDescription?>>()

    suspend fun describeImage(
        model: String,
        detail: ImageDetail = ImageDetail.LOW,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
        scene: ImageScene = ImageScene.IMAGE,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        bytes: ByteArray,
    ): MediaDescription? = describeImage(
        model = model,
        detail = detail,
        pixelBudget = pixelBudget,
        scene = scene,
        cacheKey = cacheKey,
        stickerSetName = stickerSetName,
        fallbackEmoji = fallbackEmoji,
        loadBytes = { bytes },
    )

    suspend fun describeImage(
        model: String,
        detail: ImageDetail = ImageDetail.LOW,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
        scene: ImageScene = ImageScene.IMAGE,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        loadBytes: suspend () -> ByteArray,
    ): MediaDescription? {
        val normalizedSetName = stickerSetName?.takeIf { it.isNotBlank() }
        val normalizedFallbackEmoji = fallbackEmoji?.takeIf { it.isNotBlank() }
        // 高细节精读每次直出详细结果，不读写持久化描述缓存。
        val effectiveCacheKey = cacheKey?.takeIf { it.isNotBlank() && detail == ImageDetail.LOW }

        return describeCached(effectiveCacheKey, normalizedSetName) {
            val bytes = loadBytes()
            require(bytes.isNotEmpty()) { "Image bytes must not be empty" }

            val prepared = withContext(Dispatchers.Default) {
                ImagePreprocessor.prepareForVision(bytes, pixelBudget)
            }
            val detailKey = when (detail) {
                ImageDetail.HIGH -> "high"
                ImageDetail.LOW -> "low"
            }
            val systemPrompt = promptRenderer.render(
                scene.templateName,
                mapOf(
                    "detail" to detailKey,
                    "stickerSetName" to normalizedSetName,
                    "fallbackEmoji" to normalizedFallbackEmoji,
                ),
            )
            val text = runVisionAgent(
                model = model,
                agentTag = scene.agentTag,
                systemPrompt = systemPrompt,
                content = listOf(
                    LlmInputContent.Text(scene.userPrompt),
                    LlmInputContent.Image(url = prepared.toDataUrl(), detail = detail),
                ),
            ) ?: return@describeCached null

            MediaDescription(
                text = text,
                stickerSetName = normalizedSetName,
                width = prepared.width,
                height = prepared.height,
                fromCache = false,
            )
        }
    }

    suspend fun describeAnimation(
        model: String,
        mimeType: String? = null,
        maxFrames: Int = FrameExtractor.DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
        scene: AnimationScene = AnimationScene.ANIMATION,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        bytes: ByteArray,
    ): MediaDescription? = describeAnimation(
        model = model,
        mimeType = mimeType,
        maxFrames = maxFrames,
        framePixelBudget = framePixelBudget,
        scene = scene,
        cacheKey = cacheKey,
        stickerSetName = stickerSetName,
        fallbackEmoji = fallbackEmoji,
        loadBytes = { bytes },
    )

    suspend fun describeAnimation(
        model: String,
        mimeType: String? = null,
        maxFrames: Int = FrameExtractor.DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
        scene: AnimationScene = AnimationScene.ANIMATION,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        loadBytes: suspend () -> ByteArray,
    ): MediaDescription? {
        val normalizedSetName = stickerSetName?.takeIf { it.isNotBlank() }
        val normalizedFallbackEmoji = fallbackEmoji?.takeIf { it.isNotBlank() }
        val effectiveCacheKey = cacheKey?.takeIf { it.isNotBlank() }

        return describeCached(effectiveCacheKey, normalizedSetName) {
            val bytes = loadBytes()
            val extracted = frameExtractor.extract(
                bytes = bytes,
                mimeType = mimeType,
                maxFrames = maxFrames,
                framePixelBudget = framePixelBudget,
            )
            val formattedDuration = extracted.durationSec?.let(::formatSeconds)
            val formattedTimestamps = extracted.frameTimestampsSec
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString(", ") { "${formatSeconds(it)}s" }

            val systemPrompt = promptRenderer.render(
                scene.templateName,
                mapOf(
                    "frameCount" to extracted.frames.size,
                    "duration" to formattedDuration,
                    "frameTimestamps" to formattedTimestamps,
                    "stickerSetName" to normalizedSetName,
                    "fallbackEmoji" to normalizedFallbackEmoji,
                ),
            )
            val content = buildList<LlmInputContent>(extracted.frames.size + 1) {
                add(LlmInputContent.Text(scene.userPrompt))
                for (frame in extracted.frames) {
                    add(LlmInputContent.Image(url = frame.toDataUrl(), detail = ImageDetail.LOW))
                }
            }
            val text = runVisionAgent(
                model = model,
                agentTag = scene.agentTag,
                systemPrompt = systemPrompt,
                content = content,
            ) ?: return@describeCached null

            MediaDescription(
                text = text,
                stickerSetName = normalizedSetName,
                frameCount = extracted.frames.size,
                durationSec = extracted.durationSec,
                fromCache = false,
            )
        }
    }

    private suspend fun describeCached(
        cacheKey: String?,
        fallbackSetName: String?,
        generate: suspend () -> MediaDescription?,
    ): MediaDescription? {
        if (cacheKey == null) return generate()

        findCached(cacheKey, fallbackSetName)?.let { return it }

        val deferred = CompletableDeferred<MediaDescription?>()
        val existing = inflight.putIfAbsent(cacheKey, deferred)
        if (existing != null) return existing.await()

        return try {
            val cached = findCached(cacheKey, fallbackSetName)
            val result = cached ?: generate()?.also { generated ->
                descriptions.upsert(
                    id = cacheKey,
                    altText = generated.text,
                    stickerSetName = generated.stickerSetName,
                    updatedAtMs = clock.now().toEpochMilliseconds(),
                )
            }
            inflight.remove(cacheKey, deferred)
            deferred.complete(result)
            result
        } catch (error: Throwable) {
            inflight.remove(cacheKey, deferred)
            deferred.completeExceptionally(error)
            throw error
        } finally {
            inflight.remove(cacheKey, deferred)
        }
    }

    private suspend fun findCached(
        cacheKey: String,
        fallbackSetName: String?,
    ): MediaDescription? {
        val stored = descriptions.get(cacheKey) ?: return null
        val text = stored.altText.trim()
        if (text.isEmpty()) return null
        return MediaDescription(
            text = text,
            stickerSetName = stored.stickerSetName ?: fallbackSetName,
            fromCache = true,
        )
    }

    private suspend fun runVisionAgent(
        model: String,
        agentTag: String,
        systemPrompt: String,
        content: List<LlmInputContent>,
    ): String? {
        val entry = VisionPromptEntry(at = clock.now(), content = content)
        val agentId = "media:$agentTag:${UUID.randomUUID()}"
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

        return assistant?.content
            ?.filterIsInstance<LlmOutputContent.Text>()
            ?.joinToString("") { it.text }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun formatSeconds(seconds: Double): String =
        String.format(Locale.US, "%.1f", seconds)

    private class VisionPromptEntry(
        override val at: Instant,
        private val content: List<LlmInputContent>,
    ) : TimedEntry {
        override fun toMessages(): List<LlmMessage> = listOf(LlmMessage.User(content))
    }

    companion object {
        const val IMAGE_PROMPT_TEMPLATE = "image-to-text-system.peb.md"
        const val STATIC_STICKER_PROMPT_TEMPLATE = "static-sticker-to-text-system.peb.md"
        const val STATIC_EMOJI_PROMPT_TEMPLATE = "static-emoji-to-text-system.peb.md"
        const val ANIMATION_PROMPT_TEMPLATE = "animation-to-text-system.peb.md"
        const val ANIMATED_STICKER_PROMPT_TEMPLATE = "animated-sticker-to-text-system.peb.md"
        const val ANIMATED_EMOJI_PROMPT_TEMPLATE = "animated-emoji-to-text-system.peb.md"
    }
}
