package ink.chyk.edelweiss.llm.persistence

import ink.chyk.edelweiss.database.tables.ModelRequestsTable as Requests
import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.llm.LlmResult
import ink.chyk.edelweiss.llm.ModelRequest
import ink.chyk.edelweiss.llm.RequestStatus
import ink.chyk.edelweiss.util.ExecutionError
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory

class ModelRequestLog(
    private val database: Database,
    private val modelKey: String,
    private val clock: Clock = Clock.System,
    private val onChange: (() -> Unit)? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    internal suspend fun begin(request: ModelRequest, model: String): Long? {
        val start = clock.now().toEpochNanos()
        return write {
            Requests.insert {
                it[chatId] = request.chatId
                it[agentId] = request.agentId
                it[runId] = request.runId
                it[seq] = request.seq
                it[attempt] = request.attempt
                it[purpose] = request.purpose.name
                it[Requests.modelKey] = this@ModelRequestLog.modelKey
                it[modelName] = model
                it[startedAtNs] = start
                it[status] = RequestStatus.PENDING.name
            }[Requests.id]
        }
    }

    internal suspend fun finish(
        recordId: Long,
        outcome: RequestStatus,
        result: LlmResult?,
        failure: ExecutionError?,
    ) {
        val end = clock.now().toEpochNanos()
        write {
            Requests.update({ Requests.id eq recordId }) {
                it[endedAtNs] = end
                it[status] = outcome.name
                it[finishReason] = result?.finishReason
                it[inputTokens] = result?.usage?.inputTokens
                it[outputTokens] = result?.usage?.outputTokens
                it[cacheReadTokens] = result?.usage?.cacheReadTokens
                it[cacheCreationTokens] = result?.usage?.cacheCreationTokens
                it[error] = failure?.let { detail -> Json.encodeToString(detail) }
            }
        }
    }

    internal suspend fun retried(request: ModelRequest) {
        val runId = requireNotNull(request.runId)
        val seq = requireNotNull(request.seq)
        write {
            Requests.update({
                (Requests.runId eq runId) and (Requests.seq eq seq) and
                    (Requests.attempt eq request.attempt) and (Requests.status eq RequestStatus.COMPLETED.name)
            }) {
                it[status] = RequestStatus.RETRIED.name
            }
        }
    }

    private suspend fun <T> write(block: () -> T): T? = withContext(NonCancellable) {
        try {
            withContext(Dispatchers.IO) { transaction(database) { block() } }.also { onChange?.invoke() }
        } catch (error: Exception) {
            logger.warn("Cannot record model request: modelKey={}", modelKey, error)
            null
        }
    }
}
