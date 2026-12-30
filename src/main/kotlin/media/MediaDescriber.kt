package ink.chyk.edelweiss.media

import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository.Companion.HIGH
import ink.chyk.edelweiss.media.persistence.MediaDescriptionRepository.Companion.LOW
import ink.chyk.edelweiss.prompt.PromptRenderer
import java.util.Locale
import kotlin.time.Clock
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

/** 一张静图交给视觉模型看的全部东西：系统提示词、预处理后的图片与首条用户消息内容。 */
private class PreparedImagePrompt(
    val systemPrompt: String,
    val image: PreparedImage,
    val content: List<ContentItem>,
)

/** 一次读图或追问的结果。 */
data class ImageReadingResult(
    val text: String,
    val detail: ImageDetail,
    /** 为 true 表示这条会话是刚用「原图 + 初次描述 + 当前问题」重建的，模型没见过此前的追问。 */
    val historyReset: Boolean,
)

/**
 * 泛化的懒加载图片数据源，统一提供内容哈希与字节读取能力。
 *
 * 单个实例内对 [readBytes] 和 [sha256] 做结果复用：工作区文件只需读盘一次，
 * 已知 `sha256`（如带 `mediaId` 的聊天附件）时无需读字节即可直接拿到 [sha256]，真正需要原图时才按需加载。
 */
class ImageSource(
    knownSha256: String? = null,
    private val loadBytes: suspend () -> ByteArray,
) {
    private var cachedBytes: ByteArray? = null
    private var cachedSha256: String? = knownSha256

    suspend fun sha256(): String =
        cachedSha256 ?: MediaCache.sha256(readBytes()).also { cachedSha256 = it }

    suspend fun readBytes(): ByteArray =
        cachedBytes ?: loadBytes().also { cachedBytes = it }

    companion object {
        fun fromBytes(bytes: ByteArray): ImageSource =
            ImageSource(knownSha256 = MediaCache.sha256(bytes)) { bytes }
    }
}

/**
 * 视觉转文字的唯一入口：决定视觉模型看到什么、把结果存进 `media_descriptions`，并决定会话留不留。
 *
 * 两个门面共用同一套描述缓存与 [VisionAgentRunner] 视觉会话：
 *
 * - 一次性识图（[describeImage] / [describeAnimation]）：入站的静图、贴纸、Custom Emoji 与动图。
 *   调用方给出 agent id 与描述缓存键，`retain` 决定跑完的会话留不留给后续追问。
 * - 多轮读图（[readImage] / [askAboutImage]）：`read_image` / `ask_about_image` 两个工具背后的策略。
 *   同一张图在同一 chat 里只有一条会话，身份是 `(chatId, sha256)`；不同 chat 发了同一张图，
 *   虽然共享底层的 `media_cache` 与 `media_descriptions`，读图会话彼此独立。
 *
 * 静图经 [ImagePreprocessor] 预处理，动图与 `.tgs` 经 [FrameExtractor] 按播放时间抽帧，拼成一张图后交给视觉模型。
 * 静图的 `low` 与 `high` 描述分别落盘，精读结果不覆盖入站渲染用的 `low` 行。
 */
class MediaDescriber(
    private val visionAgentRunner: VisionAgentRunner,
    private val descriptions: MediaDescriptionRepository,
    /** 按 chatId 取该 chat 的提示词渲染器；找不到时沿用全局查找顺序。 */
    private val promptRenderers: Map<String, PromptRenderer> = emptyMap(),
    private val clock: Clock = Clock.System,
) {
    //region 场景

    enum class ImageScene(
        val templateName: String,
        internal val userPrompt: String,
    ) {
        IMAGE(
            templateName = IMAGE_PROMPT_TEMPLATE,
            userPrompt = "请描述这张图片。",
        ),
        STICKER(
            templateName = STATIC_STICKER_PROMPT_TEMPLATE,
            userPrompt = "请描述这张贴纸。",
        ),
        CUSTOM_EMOJI(
            templateName = STATIC_EMOJI_PROMPT_TEMPLATE,
            userPrompt = "请描述这个表情。",
        ),
    }

    enum class AnimationScene(
        val templateName: String,
        internal val userPrompt: String,
    ) {
        ANIMATION(
            templateName = ANIMATION_PROMPT_TEMPLATE,
            userPrompt = "请描述这段动图。",
        ),
        STICKER(
            templateName = ANIMATED_STICKER_PROMPT_TEMPLATE,
            userPrompt = "请描述这张动态贴纸。",
        ),
        CUSTOM_EMOJI(
            templateName = ANIMATED_EMOJI_PROMPT_TEMPLATE,
            userPrompt = "请描述这个动态表情。",
        ),
    }

    //endregion

    //region 入站识图

    suspend fun describeImage(
        model: String,
        chatId: String,
        agentId: String,
        retain: Boolean,
        detail: ImageDetail = ImageDetail.LOW,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
        scene: ImageScene = ImageScene.IMAGE,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        bytes: ByteArray,
    ): MediaDescription = describeImage(
        model = model,
        chatId = chatId,
        agentId = agentId,
        retain = retain,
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
        chatId: String,
        agentId: String,
        retain: Boolean,
        detail: ImageDetail = ImageDetail.LOW,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
        scene: ImageScene = ImageScene.IMAGE,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        loadBytes: suspend () -> ByteArray,
    ): MediaDescription {
        val normalizedSetName = stickerSetName?.takeIf { it.isNotBlank() }

        return describeCached(cacheKey?.takeIf { it.isNotBlank() }, detail.dbValue, normalizedSetName) {
            val prompt = prepareImagePrompt(
                prompts = promptsFor(chatId),
                detail = detail,
                pixelBudget = pixelBudget,
                scene = scene,
                stickerSetName = normalizedSetName,
                fallbackEmoji = fallbackEmoji,
                bytes = loadBytes(),
            )
            MediaDescription(
                text = visionAgentRunner.describe(chatId, agentId, model, imageSeed(prompt), retain),
                stickerSetName = normalizedSetName,
                width = prompt.image.width,
                height = prompt.image.height,
            )
        }
    }

    suspend fun describeAnimation(
        model: String,
        chatId: String,
        agentId: String,
        retain: Boolean,
        mimeType: String? = null,
        maxFrames: Int = FrameExtractor.DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
        scene: AnimationScene = AnimationScene.ANIMATION,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        bytes: ByteArray,
    ): MediaDescription = describeAnimation(
        model = model,
        chatId = chatId,
        agentId = agentId,
        retain = retain,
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
        chatId: String,
        agentId: String,
        retain: Boolean,
        mimeType: String? = null,
        maxFrames: Int = FrameExtractor.DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
        scene: AnimationScene = AnimationScene.ANIMATION,
        cacheKey: String? = null,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        loadBytes: suspend () -> ByteArray,
    ): MediaDescription {
        val normalizedSetName = stickerSetName?.takeIf { it.isNotBlank() }
        val normalizedFallbackEmoji = fallbackEmoji?.takeIf { it.isNotBlank() }

        return describeCached(cacheKey?.takeIf { it.isNotBlank() }, LOW, normalizedSetName) {
            val bytes = loadBytes()
            val extracted = FrameExtractor.extract(
                bytes = bytes,
                mimeType = mimeType,
                maxFrames = maxFrames,
                framePixelBudget = framePixelBudget,
            )
            val formattedDuration = extracted.durationSec?.let(::formatSeconds)
            val formattedTimestamps = extracted.frameTimestampsSec
                .joinToString(", ") { "${formatSeconds(it)}s" }

            val systemPrompt = promptsFor(chatId).render(
                scene.templateName,
                mapOf(
                    "frameCount" to extracted.frames.size,
                    "duration" to formattedDuration,
                    "frameTimestamps" to formattedTimestamps,
                    "stickerSetName" to normalizedSetName,
                    "fallbackEmoji" to normalizedFallbackEmoji,
                ),
            )
            val image = withContext(Dispatchers.Default) {
                ImagePreprocessor.stitchFrames(extracted.frames)
            }
            val content = listOf(
                ContentItem.InputText(scene.userPrompt),
                ContentItem.InputImage(
                    imageUrl = image.toDataUrl(),
                    detail = if (extracted.frames.size > 1) "high" else "low",
                ),
            )
            MediaDescription(
                text = visionAgentRunner.describe(
                    chatId = chatId,
                    agentId = agentId,
                    model = model,
                    seed = VisionSeed(systemPrompt, listOf(ResponseItem.Message("user", content))),
                    retain = retain,
                ),
                stickerSetName = normalizedSetName,
                frameCount = extracted.frames.size,
                durationSec = extracted.durationSec,
            )
        }
    }

    //endregion

    //region 读图工具与多轮读图

    /**
     * 让这张图以指定清晰度被读过，返回描述文字。
     *
     * 命中已有描述时直接返回，不再调模型；否则生成描述并落盘到对应详略的行。
     * 已经升级过 `high` 的图再请求 `low` 不会降级，直接返回 `high` 描述。
     * `high` 会把这条会话单向升级：旧会话被移除，新会话以精读结果作为种子。
     */
    suspend fun readImage(
        chatId: String,
        model: String,
        pixelBudget: Int?,
        source: ImageSource,
        detail: ImageDetail,
    ): ImageReadingResult {
        val descriptionId = imageDescriptionId(source.sha256())
        // 已升级过 high 的图不再降级，也不重建会话：精读结果就是它此后唯一的描述。
        val high = descriptions.get(descriptionId, HIGH)?.altText?.trim()
        if (!high.isNullOrEmpty()) return ImageReadingResult(high, ImageDetail.HIGH, false)

        // 已有该详略的描述就直接复用：命中入站 low 描述时不预先建会话，追问发现会话不在时再按种子重建。
        val description = describeCached(descriptionId, detail.dbValue, fallbackSetName = null) {
            val prompt = prepareImagePrompt(
                prompts = promptsFor(chatId),
                detail = detail,
                pixelBudget = pixelBudget,
                bytes = source.readBytes(),
            )
            MediaDescription(
                text = visionAgentRunner.describe(
                    chatId = chatId,
                    agentId = visionAgentId(chatId, descriptionId),
                    model = model,
                    seed = imageSeed(prompt),
                    retain = true,
                ),
            )
        }
        return ImageReadingResult(description.text, detail, false)
    }

    /**
     * 围绕已读过的图片发起一次追问，清晰度完全继承这张图当前的会话状态。
     *
     * 这张图没有任何描述（既没入站识图，也没 `read_image` 过）时如实报错，不静默代跑一次读图。
     */
    suspend fun askAboutImage(
        chatId: String,
        model: String,
        pixelBudget: Int?,
        source: ImageSource,
        question: String,
    ): ImageReadingResult {
        val descriptionId = imageDescriptionId(source.sha256())
        val detail = currentDetail(descriptionId)
        val answer = visionAgentRunner.ask(
            chatId = chatId,
            agentId = visionAgentId(chatId, descriptionId),
            model = model,
            question = question,
            rebuildSeed = { rebuildSeed(descriptionId, pixelBudget, source, detail, promptsFor(chatId)) },
        )
        return ImageReadingResult(answer.text, detail, answer.historyReset)
    }

    /**
     * 这张图当前该用的清晰度：持久化里已有 `high` 行即为 `high`，否则为 `low`。
     *
     * 以落盘为准而不是内存会话为准——会话可能刚被淘汰或随进程重启消失，而升级过的事实仍然在表里。
     */
    private suspend fun currentDetail(descriptionId: String): ImageDetail =
        if (findCached(descriptionId, HIGH, fallbackSetName = null) != null) ImageDetail.HIGH else ImageDetail.LOW

    /** 重建会话用的种子：原图 + 该清晰度下的初次描述；还没有任何描述就如实报错。 */
    private suspend fun rebuildSeed(
        descriptionId: String,
        pixelBudget: Int?,
        source: ImageSource,
        detail: ImageDetail,
        prompts: PromptRenderer,
    ): VisionSeed {
        val description = findCached(descriptionId, detail.dbValue, fallbackSetName = null)?.text
            ?: throw ImageReadingException(
                "This image has not been described yet. Read it once before you ask about it.",
            )
        val prompt = prepareImagePrompt(
            prompts = prompts,
            detail = detail,
            pixelBudget = pixelBudget,
            bytes = source.readBytes(),
        )
        return VisionSeed(
            systemPrompt = prompt.systemPrompt,
            messages = listOf(
                ResponseItem.Message("user", prompt.content),
                ResponseItem.Message("assistant", listOf(ContentItem.OutputText(description))),
            ),
        )
    }

    //endregion

    //region 视觉输入与描述缓存

    /** 按清晰度渲染静图的系统提示词与首条用户消息，不调用模型。 */
    private suspend fun prepareImagePrompt(
        prompts: PromptRenderer,
        detail: ImageDetail,
        pixelBudget: Int? = ImagePreprocessor.DEFAULT_IMAGE_PIXEL_BUDGET,
        scene: ImageScene = ImageScene.IMAGE,
        stickerSetName: String? = null,
        fallbackEmoji: String? = null,
        bytes: ByteArray,
    ): PreparedImagePrompt {
        require(bytes.isNotEmpty()) { "Image bytes must not be empty" }
        val normalizedSetName = stickerSetName?.takeIf { it.isNotBlank() }
        val image = withContext(Dispatchers.Default) {
            ImagePreprocessor.prepareForVision(bytes, pixelBudget)
        }
        val systemPrompt = prompts.render(
            scene.templateName,
            mapOf(
                "detail" to detail.dbValue,
                "stickerSetName" to normalizedSetName,
                "fallbackEmoji" to fallbackEmoji?.takeIf { it.isNotBlank() },
            ),
        )
        return PreparedImagePrompt(
            systemPrompt = systemPrompt,
            image = image,
            content = listOf(
                ContentItem.InputText(scene.userPrompt),
                ContentItem.InputImage(imageUrl = image.toDataUrl(), detail = detail.name.lowercase()),
            ),
        )
    }

    /** 查缓存 → 没有就生成 → 落盘。 */
    private suspend fun describeCached(
        cacheKey: String?,
        detail: String,
        fallbackSetName: String?,
        generate: suspend () -> MediaDescription,
    ): MediaDescription {
        if (cacheKey == null) return generate()

        findCached(cacheKey, detail, fallbackSetName)?.let { return it }

        return generate().also { generated ->
            descriptions.upsert(
                id = cacheKey,
                detail = detail,
                altText = generated.text,
                stickerSetName = generated.stickerSetName,
                updatedAtNs = clock.now().toEpochNanos(),
            )
        }
    }

    private suspend fun findCached(
        cacheKey: String,
        detail: String,
        fallbackSetName: String?,
    ): MediaDescription? {
        val stored = descriptions.get(cacheKey, detail) ?: return null
        val text = stored.altText.trim()
        if (text.isEmpty()) return null
        return MediaDescription(
            text = text,
            stickerSetName = stored.stickerSetName ?: fallbackSetName,
            fromCache = true,
        )
    }

    //endregion

    private fun imageSeed(prompt: PreparedImagePrompt): VisionSeed =
        VisionSeed(prompt.systemPrompt, listOf(ResponseItem.Message("user", prompt.content)))

    private fun promptsFor(chatId: String): PromptRenderer =
        promptRenderers[chatId] ?: PromptRenderer.default

    /** 描述表里静图的缓存键；`low` 与 `high` 共用这一个 id，靠 `detail` 列分行。 */
    private fun imageDescriptionId(sha256: String): String = "img_$sha256"

    /** 描述表里详略那一列的取值。 */
    private val ImageDetail.dbValue: String
        get() = when (this) {
            ImageDetail.HIGH -> HIGH
            ImageDetail.LOW -> LOW
        }

    private fun formatSeconds(seconds: Double): String =
        String.format(Locale.US, "%.3f", seconds).trimEnd('0').trimEnd('.')

    companion object {
        const val IMAGE_PROMPT_TEMPLATE = "image-to-text-system.peb.md"
        const val STATIC_STICKER_PROMPT_TEMPLATE = "static-sticker-to-text-system.peb.md"
        const val STATIC_EMOJI_PROMPT_TEMPLATE = "static-emoji-to-text-system.peb.md"
        const val ANIMATION_PROMPT_TEMPLATE = "animation-to-text-system.peb.md"
        const val ANIMATED_STICKER_PROMPT_TEMPLATE = "animated-sticker-to-text-system.peb.md"
        const val ANIMATED_EMOJI_PROMPT_TEMPLATE = "animated-emoji-to-text-system.peb.md"
    }
}
