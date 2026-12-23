package ink.chyk.edelweiss.chat.tools

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.agent.tool.workToolSchema
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatAttachment
import ink.chyk.edelweiss.chat.persistence.ChatEventRepository
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaId
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

const val DOWNLOAD_ATTACHMENT_TOOL_NAME = "download_attachment"

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.chat.tools.DownloadAttachmentTool")

@Serializable
private data class DownloadAttachmentArgs(
    @SerialName("file_id")
    val fileId: String,
    val path: String,
)

/**
 * 把当前聊天里某个附件的原文件写进工作区。
 *
 * 附件先按 `mediaId` 从 `media_cache` 取原文件；缓存已经没有这份字节时，才按平台引用向平台现取。
 * `mediaId` 随事件永久保存，字节按 TTL 清理，所以「有 `mediaId`」不等于字节还在。
 * 下载不设总时限：超过前台等待窗口的调用由框架转成后台任务，一直跑到结束。
 *
 * 取不到字节时只告诉模型这个附件已经取不回来了，本地缓存状态和平台的原始报错都只进日志：
 * 平台一侧的失败细节会引着模型去试探平台所在的那台机器，而这件事没有路可绕。
 */
fun downloadAttachmentTool(
    messageIds: MessageIdMapper,
    adapter: Adapter,
    events: ChatEventRepository,
    mediaCache: MediaCache,
    workspaceRuntime: WorkspaceRuntime,
): AgentTool = typedTool<DownloadAttachmentArgs>(
    name = DOWNLOAD_ATTACHMENT_TOOL_NAME,
    description = "Download the original file of an attachment in the current chat into the workspace. " +
        "file_id is taken from the attachment's file-id attribute in the chat context.",
    parameters = workToolSchema {
        string(
            name = "file_id",
            description = "The file-id of an attachment in the chat.",
            required = true,
        )
        string(
            name = "path",
            description = "Destination file path in the workspace.",
            required = true,
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    backgroundable = true,
    defaultIntention = { args -> "Download attachment ${args.fileId} to ${args.path}" },
    validate = { args ->
        buildList {
            if (args.path.isBlank()) add("path must not be blank")
            if (parseFileId(args.fileId) == null) add("file_id must look like messageId:index")
        }
    },
) { args ->
    val chatId = messageIds.chatId
    val (id, index) = requireNotNull(parseFileId(args.fileId)) { "file_id must look like messageId:index" }
    val messageId = messageIds.platformId(id, events)
        ?: return@typedTool ToolOutcome.error("Message $id is unavailable in this chat.")
    val attachments = events.loadMessageAttachments(chatId, messageId)
        ?: return@typedTool ToolOutcome.error("Message $id is unavailable in this chat.")
    val attachment = attachments.getOrNull(index)
        ?: return@typedTool ToolOutcome.error(
            "Message $id has ${attachments.size} attachment(s); index $index is out of range.",
        )

    when (val bytes = fetchBytes(chatId, attachment, adapter, mediaCache)) {
        is FetchResult.Bytes -> {
            try {
                workspaceRuntime.writeFile(args.path, bytes.value, Duration.INFINITE)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                return@typedTool ToolOutcome.error(
                    "Attachment was fetched but writing the workspace file failed: " +
                        (error.message ?: error::class.simpleName),
                )
            }
            logger.info(
                "download_attachment called: chatId={} messageId={} index={} size={}",
                chatId, messageId, index, bytes.value.size,
            )
            ToolOutcome.json(
                element = buildJsonObject {
                    put("path", args.path)
                    put("size", bytes.value.size)
                },
            )
        }

        is FetchResult.Failed -> {
            logger.warn(
                "download_attachment failed: chatId={} messageId={} index={} mediaId={} hasFileRef={} reason={}",
                chatId, messageId, index, attachment.mediaId, attachment.fileRef != null, bytes.reason,
            )
            ToolOutcome.error("This attachment is no longer retrievable.")
        }
    }
}

private sealed interface FetchResult {
    class Bytes(val value: ByteArray) : FetchResult
    class Failed(val reason: String) : FetchResult
}

private suspend fun fetchBytes(
    chatId: String,
    attachment: ChatAttachment,
    adapter: Adapter,
    mediaCache: MediaCache,
): FetchResult {
    val mediaId = attachment.mediaId
    if (mediaId != null) {
        val cached = try {
            mediaCache.get(MediaId(mediaId))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return FetchResult.Failed("Reading the local media cache failed: ${error.describe()}")
        }
        if (cached != null) return FetchResult.Bytes(cached)
    }

    val fileRef = attachment.fileRef
        ?: return FetchResult.Failed(
            if (mediaId == null) {
                "This attachment was never downloaded locally and has no platform reference left."
            } else {
                "This attachment was downloaded locally once, but the local copy has been deleted by cache " +
                    "expiry, and it has no platform reference left."
            },
        )

    val platformError = try {
        return FetchResult.Bytes(adapter.downloadMedia(attachment.copy(fileRef = fileRef)))
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        error.describe()
    }

    val localState = if (mediaId == null) {
        "The local copy was never downloaded on arrival."
    } else {
        "The local copy was downloaded on arrival but has been deleted by cache expiry."
    }
    return FetchResult.Failed("$localState Downloading from the platform also failed: $platformError")
}

/** 校验并拆分 `messageId:index`；`index` 取最后一个冒号之后的部分。 */
internal fun parseFileId(fileId: String): Pair<String, Int>? {
    val separator = fileId.lastIndexOf(':')
    if (separator <= 0) return null
    val index = fileId.substring(separator + 1).toIntOrNull() ?: return null
    if (index < 0) return null
    return fileId.substring(0, separator) to index
}

private fun Throwable.describe(): String = message ?: javaClass.simpleName
