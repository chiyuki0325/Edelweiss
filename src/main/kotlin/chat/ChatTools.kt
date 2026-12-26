package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.InstantViewAdapter
import ink.chyk.edelweiss.adapter.PlatformApiAdapter
import ink.chyk.edelweiss.adapter.ReactionAdapter
import ink.chyk.edelweiss.adapter.telegram.persistence.TelegramInstantViewImageRepository
import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentSpec
import ink.chyk.edelweiss.agent.subagent.spawnAgentTool
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolOutputLimiter
import ink.chyk.edelweiss.chat.tools.ChatImageLoader
import ink.chyk.edelweiss.chat.tools.StaySilentTool
import ink.chyk.edelweiss.chat.tools.StaySilentWithReasonTool
import ink.chyk.edelweiss.chat.tools.askAboutImageTool
import ink.chyk.edelweiss.chat.tools.downloadAttachmentTool
import ink.chyk.edelweiss.chat.tools.platformApiTool
import ink.chyk.edelweiss.chat.tools.reactMessageTool
import ink.chyk.edelweiss.chat.tools.readImageTool
import ink.chyk.edelweiss.chat.tools.sendmessage.ConcessionGuard
import ink.chyk.edelweiss.chat.tools.sendmessage.DefensiveWritingGuard
import ink.chyk.edelweiss.chat.tools.sendmessage.MessageLengthGuard
import ink.chyk.edelweiss.chat.tools.sendmessage.QueshiGuard
import ink.chyk.edelweiss.chat.tools.sendmessage.RigidContrastGuard
import ink.chyk.edelweiss.chat.tools.sendmessage.SendMessageHook
import ink.chyk.edelweiss.chat.tools.sendmessage.sendMessageTool
import ink.chyk.edelweiss.config.WebFetchBackendConfig
import ink.chyk.edelweiss.config.WebSearchProviderConfig
import ink.chyk.edelweiss.history.queryHistoryTool
import ink.chyk.edelweiss.integrations.mcp.McpClientManager
import ink.chyk.edelweiss.integrations.mcp.mcpTools
import ink.chyk.edelweiss.llm.SystemOneClient
import ink.chyk.edelweiss.media.MediaCache
import ink.chyk.edelweiss.media.MediaDescriber
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.tools.WorkTool
import ink.chyk.edelweiss.tools.bashTool
import ink.chyk.edelweiss.tools.web.DeepSeekLink
import ink.chyk.edelweiss.tools.web.DeepSeekSearchProvider
import ink.chyk.edelweiss.tools.web.HostSubstitutionLink
import ink.chyk.edelweiss.tools.web.InstantViewLink
import ink.chyk.edelweiss.tools.web.JinaLink
import ink.chyk.edelweiss.tools.web.TavilySearchProvider
import ink.chyk.edelweiss.tools.web.WebFetchLink
import ink.chyk.edelweiss.tools.web.WebSearchProvider
import ink.chyk.edelweiss.tools.web.webFetchTool
import ink.chyk.edelweiss.tools.web.webSearchTool
import io.ktor.client.HttpClient

/** 聊天工具按归属拆开的两组；子代理只拿共享工具。 */
data class ChatToolGroups(
    /** 共享工具：不依赖聊天能力，子代理也可以使用。 */
    val shared: List<AgentTool>,
    /** 聊天专属工具：涉及聊天记录或对外发言。 */
    val chatOnly: List<AgentTool>,
) {
    fun all(): List<AgentTool> = shared + chatOnly
}

/**
 * 按单个聊天会话的配置与适配器能力，装配该会话 agent 可用的全部工具。
 *
 * 由 [AgentSpec.tools] 在 agent 的壳建好之后调用，工具因此拿得到 [agent]：
 * `send_message` 的各个 guard 读写的是 [Agent.tempStates] 里本次运行的状态。
 */
fun chatTools(
    agent: Agent,
    session: ChatSession,
    workspaceRuntime: WorkspaceRuntime,
    outputLimiter: ToolOutputLimiter,
    webHttpClient: HttpClient,
    mediaCache: MediaCache,
    instantViewImages: TelegramInstantViewImageRepository,
    mediaDescriber: MediaDescriber? = null,
    systemOneClient: SystemOneClient? = null,
    mcpManager: McpClientManager,
): List<AgentTool> = chatToolGroups(
    agent = agent,
    session = session,
    workspaceRuntime = workspaceRuntime,
    outputLimiter = outputLimiter,
    webHttpClient = webHttpClient,
    mediaCache = mediaCache,
    instantViewImages = instantViewImages,
    mediaDescriber = mediaDescriber,
    systemOneClient = systemOneClient,
    mcpManager = mcpManager,
).all().map { if (it is WorkTool) ChatWorkTool(it) else it }

/** 装配聊天工具并保留「共享 / 聊天专属」的分组，供聊天与子代理分别取用。 */
fun chatToolGroups(
    agent: Agent,
    session: ChatSession,
    workspaceRuntime: WorkspaceRuntime,
    outputLimiter: ToolOutputLimiter,
    webHttpClient: HttpClient,
    mediaCache: MediaCache,
    instantViewImages: TelegramInstantViewImageRepository,
    mediaDescriber: MediaDescriber? = null,
    systemOneClient: SystemOneClient? = null,
    mcpManager: McpClientManager,
    includeChatHistory: Boolean = true,
): ChatToolGroups {
    val toolsConfig = session.chatConfig.tools
    val instantView = session.adapter as? InstantViewAdapter
    val shared = buildList {
        add(bashTool(workspaceRuntime, outputLimiter, toolsConfig.maxOutputBytes))
        toolsConfig.webSearch?.let { add(webSearchTool(buildWebSearchProvider(it, webHttpClient))) }
        toolsConfig.webFetch?.let {
            add(webFetchTool(buildWebFetchLinks(it, webHttpClient, instantView, instantViewImages)))
        }
        addAll(mcpTools(session.chatConfig.mcpServers, mcpManager, workspaceRuntime))
        add(
            queryHistoryTool(
                agent = agent,
                databasePath = session.databasePath,
                chatId = if (includeChatHistory) session.chatId else null,
                blockedUserIds = if (includeChatHistory) session.chatConfig.blockedUserIds else emptyList(),
                zone = session.zone,
            ),
        )
    }
    val chatOnly = buildList {
        agent.subagents?.let { add(ChatWorkTool(spawnAgentTool(it))) }
        add(
            sendMessageTool(
                agent, session.adapter, workspaceRuntime, session.messageIds, session.events,
                buildSendMessageHooks(session, systemOneClient),
            ),
        )

        if (session.adapter is ReactionAdapter) {
            add(
                reactMessageTool(
                    session.adapter, toolsConfig.reactMessage.disabledReactions, session.messageIds, session.events,
                ),
            )
        }

        if (toolsConfig.advancedPlatformApi.enabled) {
            val adapter = session.adapter as? PlatformApiAdapter
                ?: error("chat '${session.chatId}' enables tools.advancedPlatformApi but its adapter does not support it")
            add(platformApiTool(adapter))
        }

        add(downloadAttachmentTool(session.messageIds, session.adapter, session.events, mediaCache, workspaceRuntime))

        // 两个读图工具只在 chat 配置了 imageToText 时装配；视觉模型名与像素预算都取自同一份配置。
        session.chatConfig.imageToText?.let { imageConfig ->
            val describer = requireNotNull(mediaDescriber) {
                "mediaDescriber is required when chat '${session.chatId}' configures imageToText"
            }
            val imageLoader = ChatImageLoader(
                messageIds = session.messageIds,
                adapter = session.adapter,
                events = session.events,
                mediaCache = mediaCache,
                workspaceRuntime = workspaceRuntime,
                instantView = instantView,
                instantViewImages = instantViewImages,
            )
            add(readImageTool(describer, imageLoader, imageConfig.model, imageConfig.pixelBudget))
            add(askAboutImageTool(describer, imageLoader, imageConfig.model, imageConfig.pixelBudget))
        }

        add(
            if (toolsConfig.staySilent.recordReason) {
                StaySilentWithReasonTool
            } else {
                StaySilentTool
            },
        )
    }
    val allTools = shared + chatOnly
    val duplicates = allTools.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    require(duplicates.isEmpty()) {
        "Duplicate tool names in chat '${session.chatId}': ${duplicates.joinToString()}"
    }
    return ChatToolGroups(shared = shared, chatOnly = chatOnly)
}

private fun buildWebSearchProvider(
    config: WebSearchProviderConfig,
    httpClient: HttpClient,
): WebSearchProvider = when (config) {
    is WebSearchProviderConfig.Tavily -> TavilySearchProvider(config.apiKey, httpClient)
    is WebSearchProviderConfig.DeepSeek -> DeepSeekSearchProvider(config.apiKey, httpClient)
}

private fun buildWebFetchLinks(
    config: WebFetchBackendConfig,
    httpClient: HttpClient,
    instantView: InstantViewAdapter?,
    instantViewImages: TelegramInstantViewImageRepository,
): List<WebFetchLink> = buildList {
    add(HostSubstitutionLink())
    instantView?.let { add(InstantViewLink(it, instantViewImages)) }
    add(
        when (config) {
            is WebFetchBackendConfig.Jina -> JinaLink(config.apiKey, httpClient)
            is WebFetchBackendConfig.DeepSeek -> DeepSeekLink(config.apiKey, httpClient)
        },
    )
}

private fun buildSendMessageHooks(
    session: ChatSession,
    systemOneClient: SystemOneClient?,
): List<SendMessageHook> = buildList {
    val sendCfg = session.chatConfig.tools.sendMessage
    val humanCfg = session.chatConfig.humanLikeness
    sendCfg.maxBytes?.let { add(MessageLengthGuard(it)) }
    if (humanCfg.rejectQueshi) add(QueshiGuard())
    if (humanCfg.rejectConcession) add(ConcessionGuard())
    if (humanCfg.rejectRigidContrast) add(RigidContrastGuard())
    if (humanCfg.rejectDefensiveWriting && systemOneClient != null) {
        add(DefensiveWritingGuard(systemOneClient, session::reviewMessages))
    }
    add(session.humanLikenessTracker)
}
