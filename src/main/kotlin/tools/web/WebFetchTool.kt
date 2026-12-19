package ink.chyk.edelweiss.tools.web

import ink.chyk.edelweiss.agent.background.ToolTaskProgress
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

const val WEB_FETCH_TOOL_NAME = "web_fetch"

// 整条链的总预算。前台等待窗口只有 backgroundThresholdSec（默认 10s），所以慢页面会转后台跑完。
private val FETCH_TIMEOUT = 2.minutes

private val webFetchLogger = LoggerFactory.getLogger("ink.chyk.edelweiss.tools.web.WebFetchTool")

/** 一环抓取到的页面内容，[title] 在后端解析不出标题时为 null。 */
data class WebFetchResult(
    val title: String?,
    val content: String,
)

/** 责任链上一环对这次抓取的处理结果。 */
sealed interface WebFetchStep {
    /** 本环不处理，交给下一环；[url] 可以是改写后的地址。 */
    data class Next(val url: String) : WebFetchStep

    /** 本环已经拿到内容，链到此结束。 */
    data class Done(val result: WebFetchResult) : WebFetchStep

    /** 本环拒绝这次抓取，链到此结束，[message] 作为失败原因交给模型。 */
    data class Reject(val message: String) : WebFetchStep
}

/**
 * web_fetch 责任链上的一环。
 *
 * 链从第一环走到最后一环：拿到 [WebFetchStep.Next] 就带着新 URL 继续，拿到 [WebFetchStep.Done]
 * 或 [WebFetchStep.Reject] 就结束。中间某一环抛异常时只记日志并继续往下走；最后一环要能独立处理
 * 任何 URL，它抛异常就是整个工具失败。
 */
interface WebFetchLink {
    suspend fun fetch(url: String): WebFetchStep
}

@Serializable
private data class WebFetchArgs(
    val url: String,
)

/**
 * 抓取网页并转成 markdown 的工具。
 *
 * 位于 [ToolExecutionLane.PARALLEL]，同一 step 内的多次抓取并发执行。抓取没有外部副作用，
 * 因此声明 [ToolRecoveryPolicy.RETRYABLE]，并允许超过前台等待窗口后转后台。
 */
fun webFetchTool(links: List<WebFetchLink>): AgentTool {
    require(links.isNotEmpty()) { "web_fetch requires at least one link" }
    return typedTool<WebFetchArgs>(
        name = WEB_FETCH_TOOL_NAME,
        description =
            "Fetch a web page by URL and return its content as clean, readable markdown. " +
            "Images from Instant View pages are included as image-id references.",
        parameters = objectSchema {
            string(
                name = "url",
                description = "The URL of the page to fetch.",
                required = true,
                minLength = 1,
            )
        },
        lane = ToolExecutionLane.PARALLEL,
        recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
        backgroundable = true,
        defaultIntention = { args -> args.url },
        validate = { args ->
            buildList {
                if (args.url.isBlank()) add("url must not be blank")
            }
        },
        execute = { args ->
            currentCoroutineContext()[ToolTaskProgress]?.setLiveSummary { "Fetching: ${args.url}" }
            val result = withTimeoutOrNull(FETCH_TIMEOUT) { fetchThroughChain(links, args.url) }
                ?: return@typedTool ToolOutcome.error("web_fetch timed out after $FETCH_TIMEOUT: ${args.url}")
            ToolOutcome.text(renderResult(args.url, result))
        },
    )
}

private suspend fun fetchThroughChain(links: List<WebFetchLink>, requestedUrl: String): WebFetchResult {
    var url = requestedUrl
    for ((index, link) in links.withIndex()) {
        val step = try {
            link.fetch(url)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (index == links.lastIndex) throw error
            webFetchLogger.warn(
                "web_fetch link {} failed on {}, passing to the next link: {}",
                link::class.simpleName,
                url,
                error.message ?: error::class.simpleName,
            )
            continue
        }
        when (step) {
            is WebFetchStep.Next -> url = step.url
            is WebFetchStep.Done -> return step.result
            is WebFetchStep.Reject -> error("web_fetch rejected: ${step.message}")
        }
    }
    error("No web_fetch link handled $requestedUrl")
}

/** 结果头回显模型请求的原始地址，链上改写过的地址不外露。 */
private fun renderResult(requestedUrl: String, result: WebFetchResult): String = buildString {
    result.title?.takeIf { it.isNotBlank() }?.let { append("Title: $it\n") }
    append("URL: $requestedUrl\n\n")
    append(result.content)
}
