package ink.chyk.edelweiss.config

import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addPathSource
import java.net.Proxy
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// 配置建模

data class AppConfig(
    val models: Map<String, ModelConfig> = emptyMap(),
    val systemOne: SystemOneConfig? = null,
    val database: DatabaseConfig = DatabaseConfig(),
    val mediaCache: MediaCacheConfig = MediaCacheConfig(),
    /** 顶层：池子名 -> 该池可淘汰 agent 的常驻上限。 */
    val agentPoolSize: Map<String, Int> = emptyMap(),
    // key为mcpServers里的条目名；只有被chats引用的条目才会连接。
    val mcpServers: Map<String, McpServerConfig> = emptyMap(),
    val telegram: TelegramConfig? = null,
    val onebot: OneBotConfig? = null,
    val qqbot: QQBotConfig? = null,
    // key为统一chat ID，如telegram:-100123、onebot:123、onebot:private:456、qqbot:group:xxx、qqbot:c2c:xxx；同时决定要启动哪些平台。
    val chats: Map<String, ChatConfig> = emptyMap(),
    val toolProxy: Proxy? = null,
    val inspector: InspectorConfig? = null,
) {
    init {
        require(agentPoolSize.keys.all { it.isNotBlank() }) { "agentPoolSize的池子名不能为空" }
        require(agentPoolSize.values.all { it >= 0 }) { "agentPoolSize不能为负数" }
        for ((chatId, chat) in chats) {
            require(chat.model in models) {
                "chat '$chatId' references unknown model '${chat.model}'"
            }
            chat.imageToText?.let { imageToText ->
                require(imageToText.model in models) {
                    "chat '$chatId' imageToText references unknown model '${imageToText.model}'"
                }
            }
            chat.animationToText?.let { animationToText ->
                require(animationToText.model in models) {
                    "chat '$chatId' animationToText references unknown model '${animationToText.model}'"
                }
            }
            chat.customEmojiToText?.let { customEmojiToText ->
                require(customEmojiToText.model in models) {
                    "chat '$chatId' customEmojiToText references unknown model '${customEmojiToText.model}'"
                }
            }
            chat.sleep?.model?.let { model ->
                require(model in models) { "chat '$chatId' sleep references unknown model '$model'" }
            }
            chat.subagents?.model?.let { model ->
                require(model in models) {
                    "chat '$chatId' subagents references unknown model '$model'"
                }
            }
            for (server in chat.mcpServers) {
                require(server in mcpServers) {
                    "chat '$chatId' references unknown MCP server '$server'"
                }
            }
        }
    }

    companion object {
        private const val CONFIG_ENVIRONMENT_VARIABLE = "EDELWEISS_CONFIG"
        private const val DEFAULT_CONFIG_PATH = "config.yaml"

        /**
         * 从环境变量 `EDELWEISS_CONFIG`（必填）或工作目录 `config.yaml`（可选）加载应用配置。
         */
        @OptIn(ExperimentalHoplite::class)
        fun load(): AppConfig {
            val envPath = System.getenv(CONFIG_ENVIRONMENT_VARIABLE)?.takeIf { it.isNotBlank() }
            val (path: Path, optional: Boolean) = if (envPath != null) {
                Path(envPath) to false
            } else {
                Path(DEFAULT_CONFIG_PATH) to true
            }
            return ConfigLoaderBuilder.default()
                .addPathSource(path, optional = optional)
                .addNodeTransformer(ProfileNodeTransformer)
                .addDecoder(JsonObjectDecoder)
                .addDecoder(ProxyDecoder)
                .addDecoder(UnderscoreIntDecoder)
                .addDecoder(UnderscoreLongDecoder)
                // sealed 配置用 `type` 字段选具体子类，值是子类名，例如 chat.tools.webSearch 的 `type: Tavily`
                .withExplicitSealedTypes("type")
                .allowEmptyConfigFiles()
                .strict()
                .build()
                .loadConfigOrThrow()
        }
    }
}

data class InspectorConfig(
    val enabled: Boolean = false,
    val port: Int = 13003,
    val publicUrl: String? = null,
    val password: String = "",
) {
    val baseUrl: String get() = (publicUrl ?: "http://127.0.0.1:$port").trimEnd('/') + "/"

    init {
        require(port in 1..65535) { "inspector.port必须为有效端口" }
        require(!enabled || password.isNotBlank()) { "启用 Inspector 时必须设置 inspector.password" }
        val uri = URI(baseUrl)
        require(uri.scheme in setOf("http", "https") && uri.host != null &&
            uri.userInfo == null && uri.query == null && uri.fragment == null) { "inspector.publicUrl 必须是 HTTP(S) 基地址" }
    }

    override fun toString() = "InspectorConfig(enabled=$enabled, port=$port, publicUrl=$publicUrl, password=***)"
}

data class ChatInspectorConfig(val enabledUsers: List<String> = emptyList()) {
    fun allows(id: String?) = !id.isNullOrBlank() && (id in enabledUsers || "everyone" in enabledUsers)
}

/** 单个chat的消费配置，接入目标由AppConfig.chats的key指定。 */
data class ChatConfig(
    /** 使用的模型配置项名，对应AppConfig.models的key。 */
    val model: String = "primary",
    /** 该聊天的工作区运行时配置；不配置时使用本机默认命令前缀。 */
    val runtime: RuntimeConfig = RuntimeConfig(),
    val inspector: ChatInspectorConfig = ChatInspectorConfig(),
    /**
     * 本 chat 的提示词覆盖文件夹，相对工作目录；不配置时默认是 `./prompts`。
     * 该 chat 用到的提示词模板按「本文件夹 → classpath `prompts/`」查找同名文件。
     */
    val promptOverrideDir: String? = null,
    /** 系统提示词里 `You are {{ identityName }}.` 用的名字。 */
    val identityName: String = "Edelweiss",
    val skills: SkillsConfig = SkillsConfig(),
    // 按新增外部消息的条数限制调度队列。队列满时记录错误，消息已保存在历史中。
    val eventQueueCapacity: Int = 256,
    /** 兼容旧配置。仅在升级旧库时选择存量历史的还原方式。 */
    val projectionEnabled: Boolean = true,
    /** 为 true 时，agent 推理阶段（REASONING）收到新消息会打断重来；进入工具动作阶段（ACTING）后不再打断。 */
    val interruptInFlight: Boolean = true,
    /** 入站消息防抖配置，控制新消息到达与对方正在输入时的等待窗口。 */
    val debounce: DebounceConfig = DebounceConfig(),
    /**
     * 被屏蔽用户的平台原始ID：其消息在入站时脱敏成 blocked 占位，编辑和反应丢弃，
     * 输入状态不延长防抖等待窗口。
     */
    val blockedUserIds: List<String> = emptyList(),
    /**
     * 平台用户ID -> 渲染时优先显示的昵称。
     *
     * 启动时读取一次，不改写入站事件；对象字段参与 profile 的递归合并，所以 profile 和 entry 的映射可以按用户ID叠加。
     */
    val nicknameOverride: Map<String, String> = emptyMap(),
    /**
     * 图片转文字使用的模型；不配置时不识图，附件只保留元数据。
     *
     * 主聊天模型只处理文本，图片要在进入聊天上下文之前先转成描述。
     * 识图在入站阶段同步完成，消息进入投影时已经带上描述，和人类先看图再看聊天记录的顺序一致。
     */
    val imageToText: ImageToTextConfig? = null,
    /**
     * 动图、视频贴纸转文字使用的模型；不配置时不描述动图。
     *
     * 先抽出若干帧，再把帧和说明文字一起交给这个模型，产出可以放进聊天上下文的描述。
     */
    val animationToText: AnimationToTextConfig? = null,
    /**
     * 自定义表情（如 Telegram Custom Emoji，支持静态图与 `.tgs`/`.webm` 动态表情）转文字使用的模型；
     * 不配置时只渲染消息自带的 fallback 普通 emoji。
     */
    val customEmojiToText: CustomEmojiToTextConfig? = null,
    /**
     * 该聊天的工具装配与输出限制配置。
     */
    val tools: ChatToolsConfig = ChatToolsConfig(),
    /**
     * 该聊天使用的 MCP server，对应 AppConfig.mcpServers 的 key。
     *
     * 每个 server 的工具按其 `tools` 映射暴露给这个 chat 的 agent；配置对象存在即启用，没有额外开关。
     */
    val mcpServers: List<String> = emptyList(),
    /**
     * 拟人化写作控制配置：收拢 `send_message` 发送前硬拦截守卫与发送后滑动窗口软反馈。
     */
    val humanLikeness: HumanLikenessConfig = HumanLikenessConfig(),
    /**
     * 上下文自动压缩配置；当输入 token 超过阈值时异步压缩旧消息并推进游标。
     *
     * 不配置时使用默认阈值。摘要始终由 chat 的主模型来写。
     */
    val compaction: CompactionConfig = CompactionConfig(),

    val sleep: SleepConfig? = null,

    /**
     * 为 true 时裁剪进上下文的历史 step：只留最近 5 个没有工具调用的 step，并把最旧的超长工具结果收短。
     *
     * 默认关闭，因为群友反馈雪绒花的缓存命中率低：裁剪会在历史中段改动前缀，从改动处往后的缓存全部失效。
     */
    val trimStaleSteps: Boolean = false,

    /** 子代理能力配置；不配置时不启用。 */
    val subagents: SubagentConfig? = null,
) {
    init {
        require(eventQueueCapacity > 0) { "chat.eventQueueCapacity必须为正数" }
        require(promptOverrideDir == null || promptOverrideDir.isNotBlank()) {
            "chat.promptOverrideDir不能为空"
        }
    }
}

data class SleepConfig(
    val model: String? = null,
    val dir: String = "./data/memory",
) {
    init {
        require(dir.isNotBlank()) { "sleep.dir 不能为空" }
    }
}

/**
 * 单个 chat 的子代理配置。
 *
 * 开启后内核给聊天 agent 装配子代理能力，并用这里的参数拼出 [ink.chyk.edelweiss.agent.subagent.SubagentSpec]。
 * 模型不写时沿用 chat 自己的模型；阈值、保留窗口和输出限制分别取 chat 的压缩与工具配置。
 */
data class SubagentConfig(
    val enabled: Boolean = false,
    /** 子代理用的模型；null 时用 chat 自己的 model。 */
    val model: String? = null,
    val maxSteps: Int = 32,
    /** 这棵子树最多有几层子代理；1 表示只有直接子代理。 */
    val maxDepth: Int = 1,
) {
    init {
        require(model == null || model.isNotBlank()) { "chat.subagents.model不能为空" }
        require(maxSteps > 0) { "chat.subagents.maxSteps必须为正数" }
        require(maxDepth > 0) { "chat.subagents.maxDepth必须为正数" }
    }
}

typealias SubagentsConfig = SubagentConfig

/** 平台原生 API 工具配置；默认关闭。 */
data class AdvancedPlatformApiConfig(
    /** 为 true 时装配 `call_platform_api`，允许主聊天 agent 直接调用当前聊天平台的原始 API。 */
    val enabled: Boolean = false,
)

/**
 * 单个 chat 的工具装配与输出限制配置。
 *
 * [maxOutputBytes] 控制单次工具返回文本的统一字节上限，超限时由框架做 50%/50% 头尾截断并保存完整结果。
 * [backgroundThresholdSec] 控制允许转后台的工具在前台最多同步等待多久，超时仍未结束则自动升级为后台任务。
 * [maxConcurrentCalls] 控制同一时间最多执行多少个工具调用，前台与后台任务都算，超出的调用排队等待。
 */
data class ChatToolsConfig(
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    val backgroundThresholdSec: Long = DEFAULT_BACKGROUND_THRESHOLD_SEC,
    val maxConcurrentCalls: Int = DEFAULT_MAX_CONCURRENT_CALLS,
    val staySilent: StaySilentToolConfig = StaySilentToolConfig(),
    val sendMessage: SendMessageToolConfig = SendMessageToolConfig(),
    val reactMessage: ReactMessageToolConfig = ReactMessageToolConfig(),
    val advancedPlatformApi: AdvancedPlatformApiConfig = AdvancedPlatformApiConfig(),
    val webSearch: WebSearchProviderConfig? = null,
    val webFetch: WebFetchBackendConfig? = null,
) {
    init {
        require(maxOutputBytes > 0) { "chat.tools.maxOutputBytes必须为正数" }
        require(backgroundThresholdSec > 0) { "chat.tools.backgroundThresholdSec必须为正数" }
        require(maxConcurrentCalls > 0) { "chat.tools.maxConcurrentCalls必须为正数" }
    }

    val backgroundThreshold: Duration get() = backgroundThresholdSec.seconds

    companion object {
        const val DEFAULT_MAX_OUTPUT_BYTES = 10_240
        const val DEFAULT_BACKGROUND_THRESHOLD_SEC = 10L
        const val DEFAULT_MAX_CONCURRENT_CALLS = 8
    }
}

/**
 * `web_search` 的后端配置。配置对象存在即启用该工具，具体后端由 Hoplite 的 `type` 字段判别。
 */
sealed interface WebSearchProviderConfig {
    data class Tavily(
        val apiKey: String,
    ) : WebSearchProviderConfig {
        init {
            require(apiKey.isNotBlank()) { "chat.tools.webSearch.apiKey不能为空" }
        }
    }

    data class DeepSeek(
        val apiKey: String,
    ) : WebSearchProviderConfig {
        init {
            require(apiKey.isNotBlank()) { "chat.tools.webSearch.apiKey不能为空" }
        }
    }
}

/**
 * `web_fetch` 的后端配置。配置对象存在即启用该工具，具体后端由 Hoplite 的 `type` 字段判别；
 * 选中的后端是责任链的最后一环。
 */
sealed interface WebFetchBackendConfig {
    data class Jina(
        /** 留空时不带鉴权头，走 Jina Reader 的匿名限流。 */
        val apiKey: String = "",
    ) : WebFetchBackendConfig

    data class DeepSeek(
        val apiKey: String,
    ) : WebFetchBackendConfig {
        init {
            require(apiKey.isNotBlank()) { "chat.tools.webFetch.apiKey不能为空" }
        }
    }
}

/**
 * `react_message` 工具配置。
 *
 * [disabledReactions] 是本地策略，在平台允许的 reaction 列表上再排除指定 emoji；
 * 默认不排除任何 emoji，需要时在配置里显式写出。
 */
data class ReactMessageToolConfig(
    val disabledReactions: List<String> = emptyList(),
) {
    init {
        require(disabledReactions.none { it.isBlank() }) {
            "chat.tools.reactMessage.disabledReactions不能包含空白项"
        }
    }
}

/** `stay_silent` 工具配置；[recordReason] 为 true 时附带可选的 `reason` 字段。 */
data class StaySilentToolConfig(
    val recordReason: Boolean = true,
)

/**
 * `send_message` 工具配置。
 *
 * [maxBytes] 为非 focus 模式下普通文本的 UTF-8 字节上限（含代码块或引用块时豁免），设为 null 时不限长。
 */
data class SendMessageToolConfig(
    val maxBytes: Int? = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxBytes == null || maxBytes > 0) { "chat.tools.sendMessage.maxBytes必须为正数" }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 512
    }
}

/**
 * 聊天的拟人化写作控制配置。
 *
 * 发送后滑动窗口启发式与 `<human-likeness>` 尾部提示词反馈出自
 * https://github.com/Menci/Cahciua （旧 Edelweiss 的上游）；
 * 发送前硬拦截守卫在 focus 模式下自动跳过，且单次运行内每种最多拦截一次。
 */
data class HumanLikenessConfig(
    /** 拦截含「确实」的草稿（主要针对 DeepSeek V4 系列高频口癖）。 */
    val rejectQueshi: Boolean = true,
    /** 拦截独立成句的「我认 / 认栽」消极让步（主要针对 Opus 4.6 / DeepSeek 0731 口头禅）。 */
    val rejectConcession: Boolean = true,
    /** 拦截「不是…而是… / 是…不是… / 不是…是…」固定对比模板（各 LLM 常见通病）。 */
    val rejectRigidContrast: Boolean = true,
    /** 命中关键字时调用全局 `systemOne` 审查防御性写作（主要针对 GPT 系列「东坡语法」，需配置顶层 `systemOne`）。 */
    val rejectDefensiveWriting: Boolean = true,
    /** 检测句尾句号（`。` 或单个 `.`，排除省略号）。 */
    val trailingPeriod: Boolean = true,
    /** 检测短句（≤32 字符）内密集使用分句标点（`，,、；;：:` ≥ 2 个）。 */
    val denseClausePunctuation: Boolean = true,
    /** 检测单条消息里出现多处 Markdown `**加粗**` / `__加粗__`。 */
    val multipleMarkdownBold: Boolean = true,
    /** 检测单条消息里使用 Markdown 无序或有序列表。 */
    val markdownList: Boolean = true,
    /** 检测单条消息里使用 Markdown 标题（`#`）。 */
    val markdownHeader: Boolean = true,
    /** 检测单条消息里包含换行符。 */
    val newline: Boolean = true,
    /** 人设词 -> 近 5 条消息累计出现达到该次数后提醒减少使用，避免生硬「卖人设」。 */
    val reducePersonaWords: Map<String, Int> = emptyMap(),
) {
    init {
        reducePersonaWords.forEach { (word, threshold) ->
            require(word.isNotBlank()) { "chat.humanLikeness.reducePersonaWords词条不能为空" }
            require(threshold > 0) { "chat.humanLikeness.reducePersonaWords['$word']阈值必须为正数" }
        }
    }
}

/**
 * 单个chat的识图模型配置。
 *
 * 配置对象存在即启用，没有额外的开关；[model] 引用 AppConfig.models 里的条目。
 * [pixelBudget] 控制送往视觉模型前的单图最大像素预算（默认 1024*768）；设为 null 时不缩放，只铺白底转 PNG。
 */
data class ImageToTextConfig(
    val model: String,
    val pixelBudget: Int? = DEFAULT_IMAGE_PIXEL_BUDGET,
) {
    init {
        require(model.isNotBlank()) { "chat.imageToText.model不能为空" }
        require(pixelBudget == null || pixelBudget > 0) { "chat.imageToText.pixelBudget必须为正数" }
    }

    companion object {
        const val DEFAULT_IMAGE_PIXEL_BUDGET = 1024 * 768
    }
}

/**
 * 单个chat的动图描述配置。
 *
 * [maxFrames] 是抽取帧数上限；[framePixelBudget] 控制每一帧送往视觉模型前的最大像素预算
 * （默认 512*512，设为 null 时不缩放）。
 */
data class AnimationToTextConfig(
    val model: String,
    val maxFrames: Int = 5,
    val framePixelBudget: Int? = DEFAULT_FRAME_PIXEL_BUDGET,
) {
    init {
        require(model.isNotBlank()) { "chat.animationToText.model不能为空" }
        require(maxFrames > 0) { "chat.animationToText.maxFrames必须为正数" }
        require(framePixelBudget == null || framePixelBudget > 0) {
            "chat.animationToText.framePixelBudget必须为正数"
        }
    }

    companion object {
        const val DEFAULT_FRAME_PIXEL_BUDGET = 512 * 512
    }
}

/**
 * 单个 chat 的自定义表情转文字配置。
 *
 * 静态与动态自定义表情（普通图、`.tgs` Lottie、`.webm` 视频）共用该配置；
 * [maxFrames] 控制动态表情抽取帧数上限；[framePixelBudget] 控制送往视觉模型前的像素预算
 * （默认 512*512，设为 null 时不缩放）。
 */
data class CustomEmojiToTextConfig(
    val model: String,
    val maxFrames: Int = 5,
    val framePixelBudget: Int? = AnimationToTextConfig.DEFAULT_FRAME_PIXEL_BUDGET,
) {
    init {
        require(model.isNotBlank()) { "chat.customEmojiToText.model不能为空" }
        require(maxFrames > 0) { "chat.customEmojiToText.maxFrames必须为正数" }
        require(framePixelBudget == null || framePixelBudget > 0) {
            "chat.customEmojiToText.framePixelBudget必须为正数"
        }
    }
}

/**
 * 单个 chat 的消息防抖配置，字段对齐旧版 Edelweiss。
 *
 * 首条消息到达时等待 [initialDelayMs]；等待期间继续来消息或收到 typing 信号时按 [typingExtendMs] 顺延；
 * 整批消息最晚不超过 [maxDelayMs] 就会拉起 agent。[typingExemptUsers] 中的用户触发的 typing 不延长等待。
 */
data class DebounceConfig(
    val initialDelayMs: Long = 5_000,
    val typingExtendMs: Long = 5_000,
    val maxDelayMs: Long = 30_000,
    val typingExemptUsers: List<String> = emptyList(),
) {
    init {
        require(initialDelayMs >= 0) { "chat.debounce.initialDelayMs不能为负数" }
        require(typingExtendMs >= 0) { "chat.debounce.typingExtendMs不能为负数" }
        require(maxDelayMs >= 0) { "chat.debounce.maxDelayMs不能为负数" }
    }
}

/**
 * 单个 chat 的上下文压缩配置。
 *
 * [maxContextTokens] 为触发自动压缩的输入 token 阈值；[workingWindowTokens] 为压缩时保留在尾部的
 * 近期原始上下文预算。摘要始终用当前 chat 的主模型来写。
 */
data class CompactionConfig(
    val maxContextTokens: Long = 200_000,
    val workingWindowTokens: Long = 8_000,
) {
    init {
        require(maxContextTokens > 0) { "chat.compaction.maxContextTokens必须为正数" }
        require(workingWindowTokens >= 0) { "chat.compaction.workingWindowTokens不能为负数" }
        require(workingWindowTokens < maxContextTokens) {
            "chat.compaction.workingWindowTokens必须小于maxContextTokens"
        }
    }
}

data class OneBotConfig(
    val accessToken: String,
    val host: String = "127.0.0.1",
    val port: Int = 13001,
    val requestTimeoutSec: Long = 30,
) {
    init {
        require(accessToken.isNotBlank()) { "onebot.accessToken不能为空" }
        require(port in 1..65535) { "onebot.port必须为有效端口" }
        require(requestTimeoutSec > 0) { "onebot.requestTimeoutSec必须为正数" }
    }

    override fun toString(): String =
        "OneBotConfig(accessToken=***, host=$host, port=$port, requestTimeoutSec=$requestTimeoutSec)"
}

data class TelegramConfig(
    val wsUrl: String,
    val key: String,
    val requestTimeoutSec: Long = 60,
) {
    init {
        require(wsUrl.startsWith("ws://") || wsUrl.startsWith("wss://")) { "telegram.wsUrl必须是WS地址" }
        require(key.isNotBlank()) { "telegram.key不能为空" }
        require(requestTimeoutSec > 0) { "telegram.requestTimeoutSec必须为正数" }
    }

    override fun toString(): String = "TelegramConfig(key=***, requestTimeoutSec=$requestTimeoutSec)"
}

/**
 * QQ 官方 Bot 的连接配置。
 *
 * AppID / AppSecret 来自 QQ 开放平台；API v2 的 token、消息和富媒体接口都在 [apiBaseUrl] 下。
 */
data class QQBotConfig(
    val appId: String,
    val appSecret: String,
    val apiBaseUrl: String = "https://api.bot.qq.com",
    val requestTimeoutSec: Long = 30,
) {
    init {
        require(appId.isNotBlank()) { "qqbot.appId不能为空" }
        require(appSecret.isNotBlank()) { "qqbot.appSecret不能为空" }
        require(apiBaseUrl.startsWith("http://") || apiBaseUrl.startsWith("https://")) {
            "qqbot.apiBaseUrl必须是HTTP(S)地址"
        }
        require(requestTimeoutSec > 0) { "qqbot.requestTimeoutSec必须为正数" }
    }

    override fun toString(): String =
        "QQBotConfig(appId=$appId, appSecret=***, apiBaseUrl=$apiBaseUrl, requestTimeoutSec=$requestTimeoutSec)"
}

data class ModelConfig(
    val apiBaseUrl: String,
    val apiKey: String,
    val model: String,
    val apiFormat: ModelApiFormat = ModelApiFormat.CHAT_COMPLETIONS,
    val useDeveloperRole: Boolean = apiFormat == ModelApiFormat.RESPONSES,
    val maxImagesAllowed: Int? = null,
    val timeoutSec: Long? = null,
    val maxConcurrency: Int? = null,
    val extraBody: JsonObject? = null,
    val localForceMaxRetries: Int = 3,
    val toolChoice: ToolChoice? = null,
    /**
     * 模型的物理上下文窗口（token 数）。
     *
     * 未配置压缩的 agent 用它判定「上下文已用满」；配置了压缩的 agent 用它的 80% 作为
     * 发请求前同步压缩红线与超窗掐头裁剪上限。
     */
    val contextWindowTokens: Long = DEFAULT_CONTEXT_WINDOW_TOKENS,
    val proxy: Proxy? = null,
) {
    init {
        require(!useDeveloperRole || apiFormat != ModelApiFormat.ANTHROPIC_MESSAGES) {
            "ANTHROPIC_MESSAGES 不支持 useDeveloperRole=true"
        }
        require(maxConcurrency == null || maxConcurrency > 0) {
            "maxConcurrency 必须为正整数"
        }
        require(localForceMaxRetries >= 0) {
            "localForceMaxRetries 必须为非负整数"
        }
        require(contextWindowTokens > 0) {
            "contextWindowTokens 必须为正数"
        }
    }

    override fun toString(): String =
        "ModelConfig(" +
                "apiBaseUrl=$apiBaseUrl, " +
                "apiKey=***, " +
                "model=$model, " +
                "apiFormat=$apiFormat, " +
                "useDeveloperRole=$useDeveloperRole, " +
                "maxImagesAllowed=$maxImagesAllowed, " +
                "timeoutSec=$timeoutSec, " +
                "maxConcurrency=$maxConcurrency, " +
                "extraBodyKeys=${extraBody?.keys}, " +
                "localForceMaxRetries=$localForceMaxRetries, " +
                "toolChoice=$toolChoice, " +
                "contextWindowTokens=$contextWindowTokens" +
                ")"

    companion object {
        const val DEFAULT_CONTEXT_WINDOW_TOKENS = 128_000L
    }
}

@Serializable
enum class ModelApiFormat {
    CHAT_COMPLETIONS,
    RESPONSES,
    ANTHROPIC_MESSAGES,
}

enum class ToolChoice {
    FORCE,
    LOCAL_FORCE,
    NONE,
    LOCAL_NONE,
}

/**
 * System One（Typesafe.ai）判别式分类接口配置。
 *
 * 与通用对话模型不同，该接口为单次非流式打分调用，独立于 `models`；未配置时不启用对应审查能力。
 */
data class SystemOneConfig(
    val apiKey: String,
    val endpoint: String = DEFAULT_ENDPOINT,
    val model: String = DEFAULT_MODEL,
    val threshold: Double = DEFAULT_THRESHOLD,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val proxy: Proxy? = null,
) {
    init {
        require(apiKey.isNotBlank()) { "systemOne.apiKey不能为空" }
        require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            "systemOne.endpoint必须是HTTP(S)地址"
        }
        require(model.isNotBlank()) { "systemOne.model不能为空" }
        require(threshold.isFinite() && threshold in 0.0..1.0) {
            "systemOne.threshold必须在0.0到1.0之间"
        }
        require(timeoutMs > 0) { "systemOne.timeoutMs必须为正数" }
    }

    override fun toString(): String =
        "SystemOneConfig(endpoint=$endpoint, apiKey=***, model=$model, threshold=$threshold, timeoutMs=$timeoutMs)"

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.typesafe.ai/v1/systemone"
        const val DEFAULT_MODEL = "jev-latest"
        const val DEFAULT_THRESHOLD = 0.55
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}

/**
 * 单个聊天的工作区运行时配置，通过命令前缀数组驱动 shell 执行与工作区文件读写。
 *
 * 默认指向本机 `/bin/bash` 与 `/usr/bin/cat`，也可替换为 `docker exec` / `ssh` 等隔离环境命令。
 */
data class RuntimeConfig(
    val shell: List<String> = DEFAULT_SHELL,
    val readFile: List<String> = DEFAULT_READ_FILE,
    val writeFile: List<String> = DEFAULT_WRITE_FILE,
    val scratchpad: String = DEFAULT_SCRATCHPAD,
) {
    init {
        require(shell.isNotEmpty() && shell.all { it.isNotBlank() }) { "runtime.shell不能为空" }
        require(readFile.isNotEmpty() && readFile.all { it.isNotBlank() }) { "runtime.readFile不能为空" }
        require(writeFile.isNotEmpty() && writeFile.all { it.isNotBlank() }) { "runtime.writeFile不能为空" }
        require(scratchpad.isNotBlank()) { "runtime.scratchpad不能为空" }
    }

    companion object {
        val DEFAULT_SHELL = listOf("/bin/bash", "-c")
        val DEFAULT_READ_FILE = listOf("/usr/bin/cat")
        val DEFAULT_WRITE_FILE = listOf(
            "/bin/bash",
            "-c",
            """mkdir -p -- "$(dirname -- "$0")" && /usr/bin/cat > "$0"""",
        )
        const val DEFAULT_SCRATCHPAD = "/tmp/edelweiss"
    }
}

data class DatabaseConfig(
    val path: String = "./data/edelweiss.db",
)

/**
 * 单个聊天的 skill 目录配置。
 *
 * [folders] 是 workspace 里的 skills 根目录列表，每个 skill 是其中的一个子目录，入口文件为 `SKILL.md`；
 * 同名 skill 出现在多个文件夹时，靠后的文件夹优先。[root] 是旧配置的单一根目录写法，
 * 仅在未配置 [folders] 时生效。
 * 会话启动时扫描一次，刷新需要重启。
 */
data class SkillsConfig(
    val root: String? = null,
    val folders: List<String> = emptyList(),
) {
    /** 实际参与扫描的文件夹，按优先级从低到高排列。 */
    val resolvedFolders: List<String>
        get() = when {
            folders.isNotEmpty() -> folders
            root != null -> listOf(root)
            else -> listOf("./skills")
        }

    init {
        require(resolvedFolders.all { it.isNotBlank() }) { "skills 的根目录不能为空" }
    }
}

/**
 * 全局媒体缓存配置。
 *
 * 缓存以媒体内容 hash 为键落在 [dir] 目录下，跨 chat 共享，所以放在全局而不是单个 chat 下面。
 * [ttlDays] 按最近访问时间计算；超过这个天数没有再次被读取的文件会被清理。
 */
data class MediaCacheConfig(
    val dir: String = "./data/media_cache",
    val ttlDays: Int = 30,
) {
    init {
        require(dir.isNotBlank()) { "mediaCache.dir不能为空" }
        require(ttlDays > 0) { "mediaCache.ttlDays必须为正数" }
    }

    val ttl: Duration get() = ttlDays.days
}
