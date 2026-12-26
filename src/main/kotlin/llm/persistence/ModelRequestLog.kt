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
    private val onChange: ((RequestRecord?) -> Unit)? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    internal suspend fun begin(request: ModelRequest, model: String): RequestRecord? {
        val start = clock.now()
        return write {
            val id = Requests.insert {
                it[chatId] = request.chatId
                it[agentId] = request.agentId
                it[runId] = request.runId
                it[seq] = request.seq
                it[attempt] = request.attempt
                it[purpose] = request.purpose.name
                it[Requests.modelKey] = this@ModelRequestLog.modelKey
                it[modelName] = model
                it[startedAtNs] = start.toEpochNanos()
                it[status] = RequestStatus.PENDING.name
            }[Requests.id]
            RequestRecord(
                id, request.chatId, request.agentId, request.runId, request.seq, request.attempt,
                request.purpose.name, modelKey, model, start, status = RequestStatus.PENDING.name,
            )
        }?.also { onChange?.invoke(it) }
    }

    internal suspend fun finish(
        record: RequestRecord,
        outcome: RequestStatus,
        result: LlmResult?,
        failure: ExecutionError?,
    ) {
        val end = clock.now()
        val row = record.copy(
            endedAt = end, status = outcome.name, finishReason = result?.finishReason,
            inputTokens = result?.usage?.inputTokens, outputTokens = result?.usage?.outputTokens,
            cacheReadTokens = result?.usage?.cacheReadTokens, cacheCreationTokens = result?.usage?.cacheCreationTokens,
            error = failure,
        )
        write {
            Requests.update({ Requests.id eq row.id }) {
                it[endedAtNs] = end.toEpochNanos()
                it[status] = row.status
                it[finishReason] = row.finishReason
                it[inputTokens] = row.inputTokens
                it[outputTokens] = row.outputTokens
                it[cacheReadTokens] = row.cacheReadTokens
                it[cacheCreationTokens] = row.cacheCreationTokens
                it[error] = row.error?.let { detail -> Json.encodeToString(detail) }
            }
        }?.takeIf { it > 0 }?.let { onChange?.invoke(row) }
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
        }?.let { onChange?.invoke(null) }
    }

    private suspend fun <T> write(block: () -> T): T? = withContext(NonCancellable) {
        try {
            withContext(Dispatchers.IO) { transaction(database) { block() } }
        } catch (error: Exception) {
            logger.warn("Cannot record model request: modelKey={}", modelKey, error)
            null
        }
    }
}
