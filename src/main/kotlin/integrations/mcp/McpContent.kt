package ink.chyk.edelweiss.integrations.mcp

import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.UnknownResourceContents
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException

/**
 * 把 `tools/call` 的结果转成工具返回值。
 *
 * 内容块的渲染规则见 [renderContentBlocks]；没有任何内容块时退回 `structuredContent` 的 JSON。
 */
internal suspend fun mcpToolOutcome(
    result: CallToolResult,
    workspaceRuntime: WorkspaceRuntime,
): ToolOutcome {
    val text = when {
        result.content.isNotEmpty() -> renderContentBlocks(result.content, workspaceRuntime)
        result.structuredContent != null -> result.structuredContent.toString()
        else -> "(no content)"
    }
    return ToolOutcome.text(text, isError = result.isError == true)
}

/**
 * 把 MCP 的内容块渲染成给模型看的文本。
 *
 * 文本原样保留；图片、音频和二进制资源解码后写进工作区的 `scratchpad`，结果里只留一行文件路径。
 */
internal suspend fun renderContentBlocks(
    blocks: List<ContentBlock>,
    workspaceRuntime: WorkspaceRuntime,
): String = blocks.map { renderBlock(it, workspaceRuntime) }.joinToString("\n")

private suspend fun renderBlock(block: ContentBlock, workspaceRuntime: WorkspaceRuntime): String = when (block) {
    is TextContent -> block.text
    is ImageContent -> saveBase64("image", block.data, block.mimeType, workspaceRuntime)
    is AudioContent -> saveBase64("audio", block.data, block.mimeType, workspaceRuntime)
    is ResourceLink -> "[resource link: ${block.uri}]"
    is EmbeddedResource -> renderResource(block.resource, workspaceRuntime)
}

/** `resources/read` 的内容与工具结果里的内嵌资源走同一套渲染。 */
internal suspend fun renderResourceContents(
    contents: List<ResourceContents>,
    workspaceRuntime: WorkspaceRuntime,
): String = contents.map { renderResource(it, workspaceRuntime) }.joinToString("\n")

private suspend fun renderResource(
    resource: ResourceContents,
    workspaceRuntime: WorkspaceRuntime,
): String = when (resource) {
    is TextResourceContents -> "[resource ${resource.uri}]\n${resource.text}"
    is BlobResourceContents -> saveBase64("resource", resource.blob, resource.mimeType, workspaceRuntime)
    is UnknownResourceContents -> "[resource ${resource.uri}: no content]"
}

/** 解码 base64 内容并写进工作区，返回一行说明文件位置的文本；失败时如实说明原因。 */
private suspend fun saveBase64(
    kind: String,
    base64: String,
    mimeType: String?,
    workspaceRuntime: WorkspaceRuntime,
): String {
    val type = mimeType ?: "unknown type"
    val bytes = try {
        Base64.decode(base64)
    } catch (error: IllegalArgumentException) {
        return "[$kind $type: invalid base64 data]"
    }
    val directory = workspaceRuntime.config.scratchpad.trimEnd('/')
    val path = "$directory/mcp-${UUID.randomUUID().toString().take(8)}.${extensionFor(mimeType)}"
    return try {
        workspaceRuntime.writeFile(path, bytes)
        "[$kind $type, ${bytes.size} bytes, saved to $path]"
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        "[$kind $type, ${bytes.size} bytes, failed to save to $path: ${error.message ?: error.javaClass.simpleName}]"
    }
}

private fun extensionFor(mimeType: String?): String {
    val type = mimeType ?: return "bin"
    if (type.startsWith("text/")) return "txt"
    return type.substringAfter('/', missingDelimiterValue = "")
        .takeWhile { it.isLetterOrDigit() || it == '-' }
        .takeIf { it.isNotEmpty() }
        ?: "bin"
}
