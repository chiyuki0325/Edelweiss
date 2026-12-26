package ink.chyk.edelweiss.inspector

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal class InspectorReports(
    scope: CoroutineScope,
    sandboxes: SandboxQueries,
    private val queries: InspectorQueries,
    private val changes: StateFlow<Long>,
) {
    private val refresh = MutableStateFlow(0L)
    private val system = flow {
        while (true) {
            val version = refresh.value
            emit(read { sandboxes.systems() })
            withTimeoutOrNull(5000) { refresh.first { it != version } }
        }
    }.shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    fun refreshSystem() = refresh.update { it + 1 }

    fun watch(command: Subscription): Flow<JsonObject> = when (command.report) {
        "system" -> system
        "models" -> models(command.hours)
        "requests" -> writes.map {
            read { queries.requests(null, command.chatId, command.before, command.hours, command.issues) }
        }.distinctUntilChanged()
        else -> error("Unknown report")
    }

    private val writes = changes.transform {
        emit(Unit)
        delay(500)
    }

    private fun models(hours: Int) = flow {
        var previous: InspectorQueries.Usage? = null
        writes.collect {
            val report = read {
                val usage = queries.usage(hours)
                if (usage == previous) return@collect
                queries.models(usage, previous).also { previous = usage }
            }
            if ("error" in report) previous = null
            emit(report)
        }
    }

    private inline fun read(block: () -> JsonObject): JsonObject = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        buildJsonObject { put("error", e.message ?: "读取失败") }
    }
}
