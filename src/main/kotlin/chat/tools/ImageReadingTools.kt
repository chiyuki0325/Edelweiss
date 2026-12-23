package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.InstantViewAdapter
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.agent.tool.workToolSchema
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.model.ChatAttachmentType
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.llm.ImageDetail
import ink.chyk.edelweiss.media.ImageReadingException
import ink.chyk.edelweiss.media.ImageSource
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.media.MediaId
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

const val READ_IMAGE_TOOL_NAME = "read_image"
const val ASK_ABOUT_IMAGE_TOOL_NAME = "ask_about_image"

@Serializable
private data class ReadImageArgs(
    @SerialName("file_id")
    val fileId: String? = null,
    @SerialName("image_id")
    val imageId: String? = null,
    val path: String? = null,
    val detail: String? = null,
)

@Serializable
private data class AskAboutImageArgs(
    @SerialName("file_id")
    val fileId: String? = null,
    @SerialName("image_id")
    val imageId: String? = null,
    val path: String? = null,
    val question: String,
)

/** 两个读图工具共用的入口形状：`file_id` / `image_id` / `path` 恰好给出一个。 */
private fun validateImageSource(fileId: String?, imageId: String?, path: String?): List<String> = buildList {
    if (listOfNotNull(fileId, imageId, path).size != 1)
        add("Give exactly one of file_id, image_id, and path.")
    if (fileId != null && parseFileId(fileId) == null) add("file_id must look like messageId:index.")
    if (imageId != null && parseImageId(imageId) == null)
        add("image_id must be a positive integer from a web_fetch result.")
    if (path != null && path.isBlank()) add("path must not be blank.")
}

/**
 * 让视觉模型看一张图，返回文字描述。
 *
 * 一张图在同一个 chat 里只有一条读图会话，`file_id`、`image_id` 与 `path` 只要落到相同字节就是同一张图。
 * `detail=high` 会把这条会话单向升级为精读，之后不会再降级。
 */
fun readImageTool(
    mediaDescriber: MediaDescriber,
    imageLoader: ChatImageLoader,
    model: String,
    pixelBudget: Int?,
): AgentTool = typedTool<ReadImageArgs>(
    name = READ_IMAGE_TOOL_NAME,
    description = "Look at an image and get a text description of it. " +
        "Give exactly one of file_id from the chat context, image_id from a web_fetch result, " +
        "or a path to an image file in the workspace.",
    parameters = workToolSchema {
        string(
            name = "file_id",
            description = "The file-id of an image attachment in the chat.",
        )
        string(
            name = "image_id",
            description = "The numeric ID from an <image-id:N> marker in a web_fetch result.",
        )
        string(
            name = "path",
            description = "Path to an image file in the workspace.",
        )
        string(
            name = "detail",
            description = "How much detail to read the image in.",
            enum = listOf("low", "high"),
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    backgroundable = true,
    defaultIntention = { args -> "Read image ${args.fileId ?: args.imageId ?: args.path}" },
    validate = { args ->
        buildList {
            addAll(validateImageSource(args.fileId, args.imageId, args.path))
            val detail = args.detail?.takeIf { it.isNotBlank() }
            if (detail != null && detail != "low" && detail != "high") {
                add("detail must be \"low\" or \"high\".")
            }
        }
    },
) { args ->
    val detail = when (args.detail?.takeIf { it.isNotBlank() }) {
        null, "low" -> ImageDetail.LOW
        else -> ImageDetail.HIGH
    }
    try {
        val source = imageLoader.load(args.fileId, args.imageId, args.path)
        val result = mediaDescriber.readImage(imageLoader.chatId, model, pixelBudget, source, detail)
        ToolOutcome.json(
            element = buildJsonObject {
                put("description", result.text)
                put("detail", result.detail.jsonName)
            },
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: ImageReadingException) {
        ToolOutcome.error(error.message ?: "Reading the image failed.")
    }
}

/**
 * 围绕一张读过一次的图片追问细节。
 *
 * 清晰度继承这张图在当前 chat 里的会话状态，不接受单独指定。
 * `history_reset` 只回答「这一答有没有见过此前的追问」，不解释触发的内部原因。
 */
fun askAboutImageTool(
    mediaDescriber: MediaDescriber,
    imageLoader: ChatImageLoader,
    model: String,
    pixelBudget: Int?,
): AgentTool = typedTool<AskAboutImageArgs>(
    name = ASK_ABOUT_IMAGE_TOOL_NAME,
    description = "Ask a focused follow-up question about an image that has already been read once. " +
        "Give exactly one of file_id from the chat context, image_id from a web_fetch result, " +
        "or a path to an image file in the workspace.",
    parameters = workToolSchema {
        string(
            name = "file_id",
            description = "The file-id of an image attachment in the chat.",
        )
        string(
            name = "image_id",
            description = "The numeric ID from an <image-id:N> marker in a web_fetch result.",
        )
        string(
            name = "path",
            description = "Path to an image file in the workspace.",
        )
        string(
            name = "question",
            description = "A focused follow-up question about the image.",
            required = true,
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    backgroundable = true,
    defaultIntention = { args -> "Ask about image ${args.fileId ?: args.imageId ?: args.path}" },
    validate = { args ->
        buildList {
            addAll(validateImageSource(args.fileId, args.imageId, args.path))
            if (args.question.isBlank()) add("question must not be blank.")
        }
    },
) { args ->
    try {
        val source = imageLoader.load(args.fileId, args.imageId, args.path)
        val result = mediaDescriber.askAboutImage(imageLoader.chatId, model, pixelBudget, source, args.question)
        ToolOutcome.json(
            element = buildJsonObject {
                put("answer", result.text)
                put("detail", result.detail.jsonName)
                put("history_reset", result.historyReset)
            },
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: ImageReadingException) {
        ToolOutcome.error(error.message ?: "Asking about the image failed.")
    }
}

private val ImageDetail.jsonName: String
    get() = when (this) {
        ImageDetail.HIGH -> "high"
        ImageDetail.LOW -> "low"
    }

//region 图片加载

/**
 * 绑定到单个 chat 的图片加载器：将工具入参 `file_id` / `image_id` / `path` 解析为统一的 [ImageSource]。
 *
 * 聊天附件优先按 `mediaId` 从 `media_cache` 取原字节，过期未命中再按 `fileRef` 回平台下载；
 * Instant View 图片按 `image_id` 查引用表，原字节同样优先查 `media_cache`，未命中再回 Telegram 取；
 * 工作区文件直接经 [WorkspaceRuntime.readFile] 读取。三种来源最终都按字节 `sha256` 归一。
 *
 * 失败均以 [ImageReadingException] 携带运行时事实抛出，原样交给模型。
 */
class ChatImageLoader(
    private val messageIds: MessageIdMapper,
    private val adapter: Adapter,
    private val events: ChatEventRepository,
    private val mediaCache: MediaCache,
    private val workspaceRuntime: WorkspaceRuntime,
    private val instantView: InstantViewAdapter?,
    private val instantViewImages: TelegramInstantViewImageRepository,
) {
    val chatId get() = messageIds.chatId
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 解析 `file_id` / `image_id` / `path` 三选一，返回可读取字节与内容哈希的 [ImageSource]。 */
    suspend fun load(fileId: String?, imageId: String?, path: String?): ImageSource = when {
        listOfNotNull(fileId, imageId, path).size != 1 ->
            throw ImageReadingException("Give exactly one of file_id, image_id, and path.")

        fileId != null -> {
            val attachment = loadAttachment(fileId)
            ImageSource(
                knownSha256 = attachment.mediaId,
                loadBytes = { readAttachmentBytes(attachment) },
            )
        }

        imageId != null -> {
            val id = parseImageId(imageId)
                ?: throw ImageReadingException("image_id must be a positive integer from a web_fetch result.")
            val image = instantViewImages.get(id)
                ?: throw ImageReadingException("No Instant View image with id $imageId.")
            ImageSource(
                knownSha256 = image.mediaId,
                loadBytes = { readInstantViewBytes(image) },
            )
        }

        path != null -> {
            if (path.isBlank()) throw ImageReadingException("path must not be blank.")
            ImageSource(
                knownSha256 = null,
                loadBytes = { readWorkspaceBytes(path) },
            )
        }

        else -> throw ImageReadingException("Give exactly one of file_id, image_id, and path.")
    }

    private suspend fun loadAttachment(fileId: String): ChatAttachment {
        val (id, index) = parseFileId(fileId)
            ?: throw ImageReadingException("file_id must look like messageId:index.")
        val attachments = messageIds.platformId(id, events)?.let { events.loadMessageAttachments(chatId, it) }
            ?: throw ImageReadingException("Message $id is unavailable in this chat.")
        val attachment = attachments.getOrNull(index)
            ?: throw ImageReadingException(
                "Message $id has ${attachments.size} attachment(s); index $index is out of range.",
            )
        if (attachment.type !in VISUAL_TYPES) {
            throw ImageReadingException(
                "Attachment $index of message $id is a ${attachment.type.name.lowercase()}, " +
                    "not an image.",
            )
        }
        return attachment
    }

    private suspend fun readWorkspaceBytes(path: String): ByteArray = try {
        workspaceRuntime.readFile(path)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw ImageReadingException(
            "Reading workspace file '$path' failed: ${error.describe()}",
            error,
        )
    }

    private suspend fun readAttachmentBytes(attachment: ChatAttachment): ByteArray {
        attachment.mediaId?.let { mediaId ->
            val cached = try {
                mediaCache.get(MediaId(mediaId))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw ImageReadingException("Reading the local media cache failed: ${error.describe()}", error)
            }
            if (cached != null) return cached
        }

        val fileRef = attachment.fileRef ?: throw ImageReadingException(
            if (attachment.mediaId == null) {
                "This attachment was never downloaded locally and has no platform reference left."
            } else {
                "This attachment's local copy has been deleted by cache expiry, and it has no platform " +
                    "reference left."
            },
        )
        return try {
            adapter.downloadMedia(attachment.copy(fileRef = fileRef))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw ImageReadingException("Downloading this attachment from the platform failed: ${error.describe()}", error)
        }
    }

    private suspend fun readInstantViewBytes(image: TelegramInstantViewImageRepository.StoredInstantViewImage): ByteArray {
        image.mediaId?.let { mediaId ->
            val cached = try {
                mediaCache.get(MediaId(mediaId))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw ImageReadingException("Reading the local media cache failed: ${error.describe()}", error)
            }
            if (cached != null) return cached
        }

        val loader = instantView
            ?: throw ImageReadingException("Instant View image ${image.id} is only available in Telegram chats.")
        val bytes = try {
            loader.downloadInstantViewPhoto(image.pageUrl, image.photoId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw ImageReadingException("Downloading Instant View image ${image.id} failed: ${error.describe()}", error)
        }
        if (bytes.isEmpty()) throw ImageReadingException("Instant View image ${image.id} is empty.")

        try {
            val mediaId = mediaCache.put(bytes)
            instantViewImages.setMediaId(image.id, mediaId.value)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("Caching Instant View image {} failed: {}", image.id, error.message ?: error::class.simpleName)
        }
        return bytes
    }

    private companion object {
        /** 能交给视觉模型的静态图类型；动图、视频与语音走不进来。 */
        val VISUAL_TYPES = setOf(ChatAttachmentType.PHOTO, ChatAttachmentType.STICKER, ChatAttachmentType.DOCUMENT)
    }
}

private fun Throwable.describe(): String = message ?: javaClass.simpleName

private fun parseImageId(value: String): Long? = value.toLongOrNull()?.takeIf { it > 0 }

//endregion
