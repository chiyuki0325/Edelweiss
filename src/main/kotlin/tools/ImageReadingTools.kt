package ink.chyk.edelweiss.tools

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatAttachment
import ink.chyk.edelweiss.adapter.models.ChatAttachmentType
import ink.chyk.edelweiss.agent.AgentTool
import ink.chyk.edelweiss.agent.ToolExecutionLane
import ink.chyk.edelweiss.agent.ToolOutcome
import ink.chyk.edelweiss.agent.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.objectSchema
import ink.chyk.edelweiss.agent.typedTool
import ink.chyk.edelweiss.database.repos.ChatEventRepository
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

const val READ_IMAGE_TOOL_NAME = "read_image"
const val ASK_ABOUT_IMAGE_TOOL_NAME = "ask_about_image"

@Serializable
private data class ReadImageArgs(
    @SerialName("file_id")
    val fileId: String? = null,
    val path: String? = null,
    val detail: String? = null,
)

@Serializable
private data class AskAboutImageArgs(
    @SerialName("file_id")
    val fileId: String? = null,
    val path: String? = null,
    val question: String,
)

/** 两个读图工具共用的入口形状：`file_id` 与 `path` 恰好给出一个。 */
private fun validateImageSource(fileId: String?, path: String?): List<String> = buildList {
    if (fileId != null && path != null) add("Give exactly one of file_id and path, not both.")
    if (fileId == null && path == null) add("Give exactly one of file_id and path.")
    if (fileId != null && parseFileId(fileId) == null) add("file_id must look like messageId:index.")
    if (path != null && path.isBlank()) add("path must not be blank.")
}

/**
 * 让视觉模型看一张图，返回文字描述。
 *
 * 一张图在同一个 chat 里只有一条读图会话，`file_id` 与 `path` 只要落到相同字节就是同一张图。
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
        "Give either file_id from the chat context or a path to an image file in the workspace.",
    parameters = objectSchema {
        string(
            name = "file_id",
            description = "The file-id of an image attachment in the chat.",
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
    defaultIntention = { args -> "Read image ${args.fileId ?: args.path}" },
    validate = { args ->
        buildList {
            addAll(validateImageSource(args.fileId, args.path))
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
        val source = imageLoader.load(args.fileId, args.path)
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
        "Give either file_id from the chat context or a path to an image file in the workspace.",
    parameters = objectSchema {
        string(
            name = "file_id",
            description = "The file-id of an image attachment in the chat.",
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
    defaultIntention = { args -> "Ask about image ${args.fileId ?: args.path}" },
    validate = { args ->
        buildList {
            addAll(validateImageSource(args.fileId, args.path))
            if (args.question.isBlank()) add("question must not be blank.")
        }
    },
) { args ->
    try {
        val source = imageLoader.load(args.fileId, args.path)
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
 * 绑定到单个 chat 的图片加载器：将工具入参 `file_id` / `path` 解析为统一的 [ImageSource]。
 *
 * 聊天附件优先按 `mediaId` 从 `media_cache` 取原字节，过期未命中再按 `fileRef` 回平台下载；
 * 工作区文件直接经 [WorkspaceRuntime.readFile] 读取。两种来源最终都按字节 `sha256` 归一。
 *
 * 失败均以 [ImageReadingException] 携带运行时事实抛出，原样交给模型。
 */
class ChatImageLoader(
    val chatId: String,
    private val adapter: Adapter,
    private val events: ChatEventRepository,
    private val mediaCache: MediaCache,
    private val workspaceRuntime: WorkspaceRuntime,
) {
    /** 解析 `file_id` 或 `path` 二选一，返回可读取字节与内容哈希的 [ImageSource]。 */
    suspend fun load(fileId: String?, path: String?): ImageSource = when {
        fileId != null && path != null ->
            throw ImageReadingException("Give exactly one of file_id and path, not both.")

        fileId != null -> {
            val attachment = loadAttachment(fileId)
            ImageSource(
                knownSha256 = attachment.mediaId,
                loadBytes = { readAttachmentBytes(attachment) },
            )
        }

        path != null -> {
            if (path.isBlank()) throw ImageReadingException("path must not be blank.")
            ImageSource(
                knownSha256 = null,
                loadBytes = { readWorkspaceBytes(path) },
            )
        }

        else -> throw ImageReadingException("Give exactly one of file_id and path.")
    }

    private suspend fun loadAttachment(fileId: String): ChatAttachment {
        val (messageId, index) = parseFileId(fileId)
            ?: throw ImageReadingException("file_id must look like messageId:index.")
        val attachments = events.loadMessageAttachments(chatId, messageId)
            ?: throw ImageReadingException("Message $messageId is not in this chat's event history.")
        val attachment = attachments.getOrNull(index)
            ?: throw ImageReadingException(
                "Message $messageId has ${attachments.size} attachment(s); index $index is out of range.",
            )
        if (attachment.type !in VISUAL_TYPES) {
            throw ImageReadingException(
                "Attachment $index of message $messageId is a ${attachment.type.name.lowercase()}, " +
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
            if (cached != null) return cached.bytes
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

    private companion object {
        /** 能交给视觉模型的静态图类型；动图、视频与语音走不进来。 */
        val VISUAL_TYPES = setOf(ChatAttachmentType.PHOTO, ChatAttachmentType.STICKER, ChatAttachmentType.DOCUMENT)
    }
}

private fun Throwable.describe(): String = message ?: javaClass.simpleName

//endregion
