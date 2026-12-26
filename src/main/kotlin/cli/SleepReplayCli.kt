package ink.chyk.edelweiss.cli

import ink.chyk.edelweiss.agent.AgentHook
import ink.chyk.edelweiss.agent.AgentRegistry
import ink.chyk.edelweiss.agent.StepCompletion
import ink.chyk.edelweiss.agent.StepDecision
import ink.chyk.edelweiss.agent.persistence.AgentProgressRepository
import ink.chyk.edelweiss.agent.persistence.AgentStepRepository
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.agent.timeline.StepEntry
import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.config.ModelConfig
import ink.chyk.edelweiss.config.RuntimeConfig
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.llm.LlmApi
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmOutputContent
import ink.chyk.edelweiss.llm.llmHttpClient
import ink.chyk.edelweiss.llm.transport.SseHttpTransport
import ink.chyk.edelweiss.memory.SleepAgent
import java.nio.file.Files
import java.time.ZoneId
import kotlin.io.path.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.jdbc.Database

internal data class ReplayConfig(val models: Map<String, ModelConfig>, val chats: Map<String, ReplayChat>)
internal data class ReplayChat(
    val blockedUserIds: List<String> = emptyList(),
    val runtime: RuntimeConfig = RuntimeConfig(),
)

fun main(args: Array<String>) = runBlocking {
    require(args.size >= 5) {
        "sleepReplay <history.db> <memory-dir> <chatId> <model> [--batch-size=N] [--separate-questions] <from..through> ..."
    }
    val history = Path(args[0]).toRealPath()
    val output = Path(args[1])
    require(Files.isRegularFile(history)) { "Missing history database: $history" }
    val chatId = args[2]
    val model = args[3]
    val (options, ranges) = args.drop(4).partition { it.startsWith("--") }
    require(ranges.isNotEmpty()) { "Expected at least one from..through range" }
    val separate = "--separate-questions" in options
    val size = options.filterNot { it == "--separate-questions" }.let {
        require(it.size <= 1 && it.all { flag -> flag.startsWith("--batch-size=") }) { "Invalid options: $options" }
        it.singleOrNull()?.substringAfter('=')?.toInt() ?: 500
    }
    val config = AppConfig.loader().build().loadConfigOrThrow<ReplayConfig>()
    val chat = config.chats.getValue(chatId)
    val blocked = chat.blockedUserIds
    val entry = config.models.getValue(model)
    println("Model $model (${entry.model})")
    val db = Database.connect("jdbc:sqlite::memory:", driver = "org.sqlite.JDBC")
    val sequences = SequenceRepository(db)
    llmHttpClient(proxy = entry.proxy).use { http ->
        AgentRegistry(
            llms = mapOf(model to LlmApi.from(entry, SseHttpTransport(http))),
            stepRepository = AgentStepRepository(db),
            progressRepository = AgentProgressRepository(db, sequences),
            sequencer = sequences,
        ).use { registry ->
            val agent = SleepAgent(registry, WorkspaceRuntime(chat.runtime), output, history, model, ZoneId.of("Asia/Shanghai"), separate)
            for (range in ranges) {
                val bounds = range.split("..")
                require(bounds.size == 2) { "Expected from..through, got $range" }
                val (from, through) = bounds.map(String::toLong)
                val batches = agent.batches(chatId, blocked, from..through, size)
                for (batch in batches) {
                    println("Review $batch")
                    agent.review(chatId, blocked, batch.first, batch.last, listOf(ReplayLog))
                    println("Reviewed $batch")
                }
            }
        }
    }
}

private object ReplayLog : AgentHook {
    override suspend fun onStepComplete(completion: StepCompletion): StepDecision {
        val step = completion.step
        println("Step ${step.seq} ${completion.usage}")
        val contents = step.entries.filterIsInstance<StepEntry.Assistant>().flatMap { it.content }
        if (step.agentId.startsWith("questions:")) {
            contents.filterIsInstance<LlmOutputContent.Text>().forEach { println(it.text) }
        }
        val results = step.entries.filterIsInstance<StepEntry.ToolResult>().associateBy { it.callId }
        for (call in contents.filterIsInstance<LlmOutputContent.ToolCall>()) {
            val result = results[call.callId]?.content?.filterIsInstance<LlmInputContent.Text>()
                ?.joinToString("") { it.text }.orEmpty()
            println("${call.name} ${call.arguments.jsonObject - "command"} -> ${result.lineSequence().count()} lines")
            if (result.startsWith("{\"error\"")) println(result)
        }
        return StepDecision.Continue
    }
}
