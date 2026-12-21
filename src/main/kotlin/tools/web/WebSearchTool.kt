package ink.chyk.edelweiss.tools.web

import ink.chyk.edelweiss.agent.background.ToolTaskProgress
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.agent.tool.workToolSchema
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val WEB_SEARCH_TOOL_NAME = "web_search"

private val SEARCH_TIMEOUT = 15.seconds

/** 一条搜索结果，[snippet] 是后端给出的页面内容摘要。 */
data class WebSearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

/** 一次搜索的返回，[answer] 是后端生成的综述，后端不提供时为 null。 */
data class WebSearchResponse(
    val answer: String?,
    val results: List<WebSearchHit>,
)

/**
 * 搜索后端：把一句查询变成综述和结果列表。
 *
 * 检索深度、结果条数、鉴权都是各后端自己的事，不进入工具 schema，模型只看到 `query`。
 */
interface WebSearchProvider {
    suspend fun search(query: String): WebSearchResponse
}

@Serializable
private data class WebSearchArgs(
    val query: String,
)

/**
 * 联网搜索工具。
 *
 * 位于 [ToolExecutionLane.PARALLEL]，同一 step 内的多次搜索并发执行。搜索没有外部副作用，
 * 因此声明 [ToolRecoveryPolicy.RETRYABLE]，并允许超过前台等待窗口后转后台。
 */
fun webSearchTool(provider: WebSearchProvider): AgentTool = typedTool<WebSearchArgs>(
    name = WEB_SEARCH_TOOL_NAME,
    description =
        "Search the web. Returns list of results with titles, URLs and snippets.",
    parameters = workToolSchema {
        string(
            name = "query",
            description = "The search query.",
            required = true,
            minLength = 1,
        )
    },
    lane = ToolExecutionLane.PARALLEL,
    recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
    backgroundable = true,
    defaultIntention = { args -> args.query },
    validate = { args ->
        buildList {
            if (args.query.isBlank()) add("query must not be blank")
        }
    },
    execute = { args ->
        currentCoroutineContext()[ToolTaskProgress]?.setLiveSummary { "Searching: ${args.query}" }
        val response = withTimeoutOrNull(SEARCH_TIMEOUT) { provider.search(args.query) }
            ?: return@typedTool ToolOutcome.error("web_search timed out after $SEARCH_TIMEOUT: ${args.query}")
        ToolOutcome.json(
            element = buildJsonObject {
                put("answer", response.answer)
                put(
                    "results",
                    buildJsonArray {
                        for (hit in response.results) {
                            add(
                                buildJsonObject {
                                    put("title", hit.title)
                                    put("url", hit.url)
                                    put("snippet", hit.snippet)
                                },
                            )
                        }
                    },
                )
            },
        )
    },
)
