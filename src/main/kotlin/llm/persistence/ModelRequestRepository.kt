package ink.chyk.edelweiss.llm.persistence

import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.ModelRequestsTable as Requests
import ink.chyk.edelweiss.database.toEpochNanos
import ink.chyk.edelweiss.llm.RequestStatus
import ink.chyk.edelweiss.llm.RequestPurpose
import ink.chyk.edelweiss.util.ExecutionError
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

data class ModelUsageBucket(
    val chatId: String,
    val hourStartNs: Long,
    val modelKey: String,
    val calls: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheMeasuredInputTokens: Long,
    val cacheMeasuredCalls: Long,
    val failures: Long,
    val retries: Long,
)

@Serializable
data class RequestRecord(
    val id: Long,
    val chatId: String,
    val agentId: String?,
    val runId: String?,
    val seq: Long?,
    val attempt: Int,
    val purpose: String,
    val modelKey: String,
    val modelName: String,
    val startedAt: Instant,
    val endedAt: Instant?,
    val status: String,
    val finishReason: String?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val cacheCreationTokens: Long?,
    val error: ExecutionError?,
)

class ModelRequestRepository(private val database: Database) {
    suspend fun interruptPending() = withContext(Dispatchers.IO) {
        transaction(database) {
            Requests.update({ Requests.status eq RequestStatus.PENDING.name }) {
                it[status] = RequestStatus.INTERRUPTED.name
                it[endedAtNs] = Clock.System.now().toEpochNanos()
            }
        }
    }

    suspend fun usage(fromHourNs: Long, untilHourNs: Long): List<ModelUsageBucket> = withContext(Dispatchers.IO) {
        transaction(database) {
            val sql = """
                SELECT chat_id, started_at_ns / 3600000000000 * 3600000000000 AS hour_ns, model_key,
                       COUNT(*) AS calls, SUM(input_tokens) AS inputs, SUM(output_tokens) AS outputs,
                       SUM(cache_read_tokens) AS cache_reads,
                       SUM(CASE WHEN cache_read_tokens IS NOT NULL THEN input_tokens ELSE 0 END) AS measured_inputs,
                       COUNT(cache_read_tokens) AS measured_calls,
                       SUM(status = 'FAILED') AS failures, SUM(status = 'RETRIED') AS retries
                FROM model_requests
                WHERE started_at_ns >= ? AND started_at_ns < ?
                GROUP BY chat_id, hour_ns, model_key
                ORDER BY chat_id, hour_ns, model_key
            """.trimIndent()
            (connection.connection as Connection).prepareStatement(sql).use { stmt ->
                stmt.setLong(1, fromHourNs)
                stmt.setLong(2, untilHourNs)
                stmt.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(ModelUsageBucket(
                                chatId = rows.getString("chat_id"),
                                hourStartNs = rows.getLong("hour_ns"),
                                modelKey = rows.getString("model_key"),
                                calls = rows.getLong("calls"),
                                inputTokens = rows.getLong("inputs"),
                                outputTokens = rows.getLong("outputs"),
                                cacheReadTokens = rows.getLong("cache_reads"),
                                cacheMeasuredInputTokens = rows.getLong("measured_inputs"),
                                cacheMeasuredCalls = rows.getLong("measured_calls"),
                                failures = rows.getLong("failures"),
                                retries = rows.getLong("retries"),
                            ))
                        }
                    }
                }
            }
        }
    }

    suspend fun lastFailures(agentIds: Collection<String>): Map<String, RequestRecord> = withContext(Dispatchers.IO) {
        transaction(database) {
            buildMap {
                for (id in agentIds) {
                    val row = Requests.selectAll().where { Requests.agentId eq id }
                        .andWhere { Requests.status inList listOf("COMPLETED", "FAILED", "INTERRUPTED") }
                        .orderBy(Requests.id to SortOrder.DESC).limit(1).firstOrNull() ?: continue
                    if (row[Requests.status] != "COMPLETED") put(id, record(row))
                }
            }
        }
    }

    suspend fun latest(
        agentId: String? = null,
        chatId: String? = null,
        from: Instant? = null,
        until: Instant? = null,
        before: Long? = null,
        limit: Int = 25,
        issuesOnly: Boolean = false,
        seq: Long? = null,
        attempt: Int? = null,
        purpose: RequestPurpose? = null,
    ): List<RequestRecord> = withContext(Dispatchers.IO) {
        transaction(database) {
            val query = Requests.selectAll()
            if (agentId != null) query.andWhere { Requests.agentId eq agentId }
            if (chatId != null) query.andWhere { Requests.chatId eq chatId }
            if (from != null) query.andWhere { Requests.startedAtNs greaterEq from.toEpochNanos() }
            if (until != null) query.andWhere { Requests.startedAtNs less until.toEpochNanos() }
            if (before != null) query.andWhere { Requests.id less before }
            if (purpose != null) query.andWhere { Requests.purpose eq purpose.name }
            if (seq != null) query.andWhere { Requests.seq eq seq }
            if (attempt != null) query.andWhere { Requests.attempt eq attempt }
            if (issuesOnly) query.andWhere { Requests.status inList listOf("FAILED", "RETRIED", "INTERRUPTED") }
            query.orderBy(Requests.id to SortOrder.DESC).limit(limit).map(::record)
        }
    }

    suspend fun forRuns(runIds: List<String>): List<RequestRecord> = withContext(Dispatchers.IO) {
        transaction(database) {
            Requests.selectAll().where { Requests.runId inList runIds }
                .orderBy(Requests.id to SortOrder.ASC).map(::record)
        }
    }

    private fun record(row: ResultRow) = RequestRecord(
        id = row[Requests.id],
        chatId = row[Requests.chatId],
        agentId = row[Requests.agentId],
        runId = row[Requests.runId],
        seq = row[Requests.seq],
        attempt = row[Requests.attempt],
        purpose = row[Requests.purpose],
        modelKey = row[Requests.modelKey],
        modelName = row[Requests.modelName],
        startedAt = instantFromEpochNanos(row[Requests.startedAtNs]),
        endedAt = row[Requests.endedAtNs]?.let(::instantFromEpochNanos),
        status = row[Requests.status],
        finishReason = row[Requests.finishReason],
        inputTokens = row[Requests.inputTokens],
        outputTokens = row[Requests.outputTokens],
        cacheReadTokens = row[Requests.cacheReadTokens],
        cacheCreationTokens = row[Requests.cacheCreationTokens],
        error = row[Requests.error]?.let { Json.decodeFromString<ExecutionError>(it) },
    )
}
