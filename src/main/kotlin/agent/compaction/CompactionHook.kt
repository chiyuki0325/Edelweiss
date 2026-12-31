package ink.chyk.edelweiss.agent.compaction

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.AgentEvent
import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentRunContext
import ink.chyk.edelweiss.agent.ObserveDecision
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.agent.session.RequestSnapshot
import ink.chyk.edelweiss.agent.session.Session
import ink.chyk.edelweiss.agent.session.SessionEntry.Compaction
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.session.completePrefixes
import ink.chyk.edelweiss.agent.session.render
import ink.chyk.edelweiss.config.ToolChoice
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmCall
import ink.chyk.edelweiss.llm.LlmEvent
import ink.chyk.edelweiss.llm.LlmJson
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.ModelRequest
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.llm.responses.functionCall
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.outputText
import ink.chyk.edelweiss.llm.responses.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory

internal class CompactionHook(
    private val agent: Agent,
    private val llm: LlmApi,
    private val spec: AgentCompactionSpec,
) : AgentHook {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val limit = safeContextWindow(agent.contextWindowTokens)
    private val carrier = if (llm.config.toolChoice == ToolChoice.FORCE) {
        val tool = requireNotNull(spec.forcedSummaryTool) { "Forced tool choice requires a summary tool" }
        val schema = agent.tools.single { it.name == tool.name }.parameters
        require(schema["properties"]?.jsonObject?.containsKey(tool.argument) == true) {
            "Missing summary argument ${tool.name}.${tool.argument}"
        }
        tool
    } else null

    //region 调度

    /** 只有 agent 的观察循环会发起任务。已发起的压缩随 agent 存活，可以跨越多次运行。 */
    private var active: Deferred<Unit>? = null
    @Volatile private var failedRun: String? = null

    override suspend fun afterObserve(session: Session): ObserveDecision {
        val runId = checkNotNull(currentCoroutineContext()[AgentRunContext]).id
        while (true) {
            currentCoroutineContext().ensureActive()
            val pending = active?.takeUnless { it.isCompleted }
            val snapshot = agent.requests.snapshot()
            val blocking = snapshot.tokens > limit
            if (!blocking && snapshot.tokens <= spec.maxContextTokens) break
            if (pending != null) {
                if (!blocking) break
                pending.await()
                continue
            }
            if (failedRun == runId) {
                check(!blocking) { "Compaction already failed in this run, input still exceeds $limit tokens" }
                break
            }
            val task = agent.backgroundScope.async {
                try {
                    compact(snapshot, runId, blocking)
                } catch (error: CancellationException) {
                    agent.emitEvent(AgentEvent.CompactionCancelled)
                    throw error
                } catch (error: Exception) {
                    failedRun = runId
                    agent.emitEvent(AgentEvent.CompactionFailed(error.toString(), willRetry = false))
                    logger.warn("Compaction failed: agentId={}", agent.id, error)
                    throw error
                }
            }
            active = task
            if (!blocking) break
            task.await()
        }
        return ObserveDecision.CONTINUE
    }

    //endregion

    //region 切点

    private suspend fun compact(snapshot: RequestSnapshot, runId: String, blocking: Boolean) {
        val instruction = spec.instructionPrompt(agent).trim() + carrier?.let {
            "\n\nCall ${it.name} once with the complete summary in the ${it.argument} argument."
        }.orEmpty()
        val prompt = inputMessage("developer", instruction).toJson()
        val context = snapshot.context
        val previous = context.compaction?.replacement.orEmpty()
        val prefixSize = previous.size
        val costs = snapshot.costs
        val available = limit - snapshot.overhead - TokenEstimator.estimateItem(prompt)
        val sums = LongArray(costs.size + 1)
        for (i in costs.indices) sums[i + 1] = sums[i] + costs[i]

        // 一次放不下全部积压时只覆盖最早的一段，下一次从该摘要继续。
        val cuts = completePrefixes(context.tail)
        val last = cuts.lastOrNull { sums[prefixSize + it] <= available }
        if (last == null) {
            check(!blocking) {
                "No complete prefix fits the compaction request (budget=$limit, first item=${context.tail.firstOrNull()?.id})"
            }
            return
        }
        val target = sums.last() - spec.workingWindowTokens
        val count = minOf(last, cuts.firstOrNull { sums[prefixSize + it] >= target } ?: last)
        val through = context.tail[count - 1].id
        val covered = previous + context.tail.take(count).map { it.entry as Item }
        val prefix = spec.summaryPrefix(covered)
        val call = snapshot.call.copy(input = JsonArray(snapshot.call.input.take(prefixSize + count) + prompt))
        val replacement = summarize(call, runId, context.compaction, through, prefix, sums[prefixSize + count])
        currentCoroutineContext().ensureActive()
        val saved = agent.session.compact(through, replacement)
        agent.emitEvent(AgentEvent.CompactionCompleted(saved.entry as Compaction))
    }

    //endregion

    //region 请求与摘要

    private suspend fun summarize(
        call: LlmCall,
        runId: String,
        previous: Compaction?,
        through: Long,
        prefix: List<Item>,
        coveredTokens: Long,
    ): List<Item> {
        for (attempt in 1..spec.maxAttempts) {
            currentCoroutineContext().ensureActive()
            agent.emitEvent(AgentEvent.CompactionStarted(attempt, previous, through, call))
            try {
                val request = ModelRequest(
                    agent.chatId, agent.id, runId, attempt = attempt - 1, purpose = RequestPurpose.COMPACTION,
                )
                var result: LlmResult? = null
                llm.execute(call, request).collect { if (it is LlmEvent.Completed) result = it.result }
                val summary = extract(checkNotNull(result))
                val replacement = prefix + ModelItem.of(inputMessage("user", "<conversation-summary>\n$summary\n</conversation-summary>"))
                val size = replacement.sumOf { TokenEstimator.estimateItem(it.render(agent.requests.renderer)) }
                check(size < coveredTokens) { "Summary did not shrink the prefix ($coveredTokens -> $size tokens)" }
                return replacement
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (attempt == spec.maxAttempts) throw error
                agent.emitEvent(AgentEvent.CompactionFailed(error.toString(), willRetry = true))
                delay(spec.retryDelay)
            }
        }
        error("Invalid compaction attempt limit")
    }

    private fun extract(result: LlmResult): String {
        check(result.finishReason !in listOf("incomplete", "length", "failed")) {
            "Incomplete summary: ${result.finishReason}"
        }
        val calls = result.output.mapNotNull { it.functionCall() }
        val text = if (carrier == null) {
            check(calls.isEmpty()) { "Unexpected tool call in summary" }
            result.output.outputText()
        } else {
            val call = calls.singleOrNull()
            check(call != null && call.name == carrier.name) { "Expected one ${carrier.name} summary call" }
            val args = LlmJson.parseToJsonElement(call.arguments) as? JsonObject
            val value = args?.get(carrier.argument) as? JsonPrimitive
            check(value != null && value.isString) { "Expected a string in ${carrier.argument}" }
            value.content
        }
        return text.trim().also { check(it.isNotEmpty()) { "Empty summary" } }
    }

    //endregion
}
