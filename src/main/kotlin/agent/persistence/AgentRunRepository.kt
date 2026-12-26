package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.RunEndReason
import ink.chyk.edelweiss.agent.RunTrigger
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.AgentErrorsTable as Errors
import ink.chyk.edelweiss.database.tables.AgentRunsTable as Runs
import ink.chyk.edelweiss.database.tables.ModelRequestsTable as Requests
import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.util.ExecutionError
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory

@Serializable
data class RunRecord(
    val id: Long,
    val runId: String,
    val agentId: String,
    val chatId: String,
    val startedAt: Instant,
    val endedAt: Instant?,
    val triggers: List<JsonObject>,
    val endReason: String?,
    val failedRequestId: Long?,
    val error: ExecutionError?,
)

@Serializable
data class AgentError(
    val id: Long,
    val runId: String?,
    val at: Instant,
    val source: String,
    val subject: String,
    val callId: String?,
    val error: ExecutionError,
)

class AgentRunRepository(
    private val database: Database,
    private val onIssue: ((String, AgentError) -> Unit)? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    //region 运行与异常写入

    internal suspend fun begin(
        runId: String, agentId: String, chatId: String, at: Instant, reasons: List<RunTrigger>,
    ) = write {
        Runs.insert {
            it[Runs.runId] = runId
            it[Runs.agentId] = agentId
            it[Runs.chatId] = chatId
            it[startedAtNs] = at.toEpochNanos()
            it[triggers] = Json.encodeToString(reasons.map { reason -> reason.toTriggerJson() })
        }
    }

    internal suspend fun end(runId: String, at: Instant, reason: RunEndReason, error: Throwable?, apiKey: String) = write {
        val failedRequest = if (reason == RunEndReason.FAILED) {
            Requests.selectAll().where { Requests.runId eq runId }
                .andWhere { Requests.purpose eq "AGENT" }
                .andWhere { Requests.status eq "FAILED" }
                .orderBy(Requests.id to SortOrder.DESC).limit(1).firstOrNull()?.get(Requests.id)
        } else null
        Runs.update({ Runs.runId eq runId }) {
            it[endedAtNs] = at.toEpochNanos()
            it[endReason] = reason.name
            it[failedRequestId] = failedRequest
            if (failedRequest == null && error != null) it[Runs.error] = Json.encodeToString(ExecutionError.from(error, apiKey))
        }
    }

    internal suspend fun issue(
        agentId: String, runId: String?, source: String, subject: String, detail: ExecutionError, callId: String? = null,
    ) = write {
        val at = Clock.System.now()
        val id = Errors.insert {
            it[Errors.agentId] = agentId
            it[Errors.runId] = runId
            it[atNs] = at.toEpochNanos()
            it[Errors.errorSource] = source
            it[Errors.subject] = subject
            it[Errors.callId] = callId
            it[error] = Json.encodeToString(detail)
        }[Errors.id]
        AgentError(id, runId, at, source, subject, callId, detail)
    }?.let { onIssue?.invoke(agentId, it) }

    private suspend fun <T> write(block: () -> T): T? =
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.IO) { transaction(database) { block() } }
            } catch (error: Exception) {
                logger.warn("Cannot persist agent run", error)
                null
            }
        }

    suspend fun interruptPending() = withContext(Dispatchers.IO) {
        transaction(database) {
            Runs.update({ Runs.endReason.isNull() }) {
                it[endReason] = RunEndReason.INTERRUPTED.name
                it[endedAtNs] = Clock.System.now().toEpochNanos()
            }
        }
    }

    //endregion

    //region 查询

    suspend fun lastFailureTypes(agentIds: Collection<String>): Map<String, String> = withContext(Dispatchers.IO) {
        transaction(database) {
            buildMap {
                for (id in agentIds) {
                    val row = Runs.select(Runs.error).where { Runs.agentId eq id }
                        .orderBy(Runs.id to SortOrder.DESC).limit(1).firstOrNull() ?: continue
                    val error = row[Runs.error] ?: continue
                    put(id, Json.decodeFromString<ExecutionError>(error).type.substringAfterLast('.'))
                }
            }
        }
    }

    suspend fun latest(
        agentId: String, before: Long? = null, limit: Int = 25, from: Instant? = null, until: Instant? = null,
        abnormalOnly: Boolean = false,
        runId: String? = null,
    ): List<RunRecord> = withContext(Dispatchers.IO) {
        transaction(database) {
            val query = Runs.selectAll().where { Runs.agentId eq agentId }
            if (before != null) query.andWhere { Runs.id less before }
            if (runId != null) query.andWhere { Runs.runId eq runId }
            if (abnormalOnly) {
                query.andWhere { Runs.endReason inList listOf("FAILED", "MAX_STEPS", "STOPPED", "INTERRUPTED") }
                query.andWhere { Runs.failedRequestId.isNull() }
            }
            if (from != null) query.andWhere { Runs.endedAtNs greaterEq from.toEpochNanos() }
            if (until != null) query.andWhere { Runs.endedAtNs less until.toEpochNanos() }
            query.orderBy(Runs.id to SortOrder.DESC).limit(limit).map(::record)
        }
    }

    suspend fun errors(
        agentId: String, runIds: List<String>? = null, from: Instant? = null, until: Instant? = null, limit: Int? = null,
    ): List<AgentError> = withContext(Dispatchers.IO) {
        transaction(database) {
            val query = Errors.selectAll().where { Errors.agentId eq agentId }
            if (runIds != null) query.andWhere { Errors.runId inList runIds }
            if (from != null) query.andWhere { Errors.atNs greaterEq from.toEpochNanos() }
            if (until != null) query.andWhere { Errors.atNs less until.toEpochNanos() }
            if (limit != null) query.limit(limit)
            query.orderBy(Errors.atNs to SortOrder.DESC, Errors.id to SortOrder.DESC).map {
                AgentError(
                    it[Errors.id], it[Errors.runId], instantFromEpochNanos(it[Errors.atNs]), it[Errors.errorSource],
                    it[Errors.subject], it[Errors.callId], Json.decodeFromString(it[Errors.error]),
                )
            }
        }
    }

    private fun record(row: ResultRow) = RunRecord(
        row[Runs.id], row[Runs.runId], row[Runs.agentId], row[Runs.chatId],
        instantFromEpochNanos(row[Runs.startedAtNs]), row[Runs.endedAtNs]?.let(::instantFromEpochNanos),
        Json.decodeFromString(row[Runs.triggers]), row[Runs.endReason], row[Runs.failedRequestId],
        row[Runs.error]?.let { Json.decodeFromString<ExecutionError>(it) },
    )

    //endregion
}
