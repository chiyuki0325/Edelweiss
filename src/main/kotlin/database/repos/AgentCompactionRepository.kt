package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.agent.CompactionCheckpoint
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.projector.ContextUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/**
 * agent 压缩检查点的 DB 访问层。
 *
 * 每个 agent 仅存一行，[save] 在已存在时原地覆写。
 */
class AgentCompactionRepository(
    private val database: Database,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val usersSerializer = MapSerializer(String.serializer(), ContextUser.serializer())

    suspend fun load(agentId: String): CompactionCheckpoint? = withContext(Dispatchers.IO) {
        val row = transaction(database) {
            AgentCompactionsTable.selectAll()
                .where { AgentCompactionsTable.agentId eq agentId }
                .singleOrNull()
        } ?: return@withContext null

        CompactionCheckpoint(
            agentId = row[AgentCompactionsTable.agentId],
            cutoffAt = Instant.fromEpochMilliseconds(row[AgentCompactionsTable.cutoffAtMs]),
            cutoffEventId = row[AgentCompactionsTable.cutoffEventId],
            cutoffStepId = row[AgentCompactionsTable.cutoffStepId],
            cutoffTaskCompletedAt = row[AgentCompactionsTable.cutoffTaskCompletedAtMs]
                ?.let(Instant::fromEpochMilliseconds),
            cutoffTaskId = row[AgentCompactionsTable.cutoffTaskId],
            summary = row[AgentCompactionsTable.summary],
            chatTitle = row[AgentCompactionsTable.chatTitle],
            users = json.decodeFromString(usersSerializer, row[AgentCompactionsTable.usersJson]),
            updatedAt = Instant.fromEpochMilliseconds(row[AgentCompactionsTable.updatedAtMs]),
        )
    }

    suspend fun save(checkpoint: CompactionCheckpoint) {
        withContext(Dispatchers.IO) {
            val encodedUsers = json.encodeToString(usersSerializer, checkpoint.users)
            transaction(database) {
                AgentCompactionsTable.insertIgnore {
                    it[agentId] = checkpoint.agentId
                    it[cutoffAtMs] = checkpoint.cutoffAt.toEpochMilliseconds()
                    it[cutoffEventId] = checkpoint.cutoffEventId
                    it[cutoffStepId] = checkpoint.cutoffStepId
                    it[cutoffTaskCompletedAtMs] = checkpoint.cutoffTaskCompletedAt?.toEpochMilliseconds()
                    it[cutoffTaskId] = checkpoint.cutoffTaskId
                    it[summary] = checkpoint.summary
                    it[chatTitle] = checkpoint.chatTitle
                    it[usersJson] = encodedUsers
                    it[updatedAtMs] = checkpoint.updatedAt.toEpochMilliseconds()
                }
                AgentCompactionsTable.update({ AgentCompactionsTable.agentId eq checkpoint.agentId }) {
                    it[cutoffAtMs] = checkpoint.cutoffAt.toEpochMilliseconds()
                    it[cutoffEventId] = checkpoint.cutoffEventId
                    it[cutoffStepId] = checkpoint.cutoffStepId
                    it[cutoffTaskCompletedAtMs] = checkpoint.cutoffTaskCompletedAt?.toEpochMilliseconds()
                    it[cutoffTaskId] = checkpoint.cutoffTaskId
                    it[summary] = checkpoint.summary
                    it[chatTitle] = checkpoint.chatTitle
                    it[usersJson] = encodedUsers
                    it[updatedAtMs] = checkpoint.updatedAt.toEpochMilliseconds()
                }
            }
        }
    }
}
