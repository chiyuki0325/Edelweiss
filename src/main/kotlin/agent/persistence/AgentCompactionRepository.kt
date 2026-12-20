package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.compaction.CompactionCheckpoint
import ink.chyk.edelweiss.database.instantFromEpochNanos
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.toEpochNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

/**
 * agent 压缩检查点的 DB 访问层。
 *
 * 每个 agent 仅存一行，[save] 在已存在时原地覆写。
 */
class AgentCompactionRepository(
    private val database: Database,
) {
    suspend fun load(agentId: String): CompactionCheckpoint? = withContext(Dispatchers.IO) {
        val row = transaction(database) {
            AgentCompactionsTable.selectAll()
                .where { AgentCompactionsTable.agentId eq agentId }
                .singleOrNull()
        } ?: return@withContext null

        CompactionCheckpoint(
            agentId = row[AgentCompactionsTable.agentId],
            cutoffSeq = row[AgentCompactionsTable.cutoffSeq],
            summary = row[AgentCompactionsTable.summary],
            updatedAt = instantFromEpochNanos(row[AgentCompactionsTable.updatedAtNs]),
        )
    }

    suspend fun save(checkpoint: CompactionCheckpoint, persistState: (Long) -> Unit = {}) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                AgentCompactionsTable.upsert {
                    it[agentId] = checkpoint.agentId
                    it[cutoffSeq] = checkpoint.cutoffSeq
                    it[summary] = checkpoint.summary
                    it[updatedAtNs] = checkpoint.updatedAt.toEpochNanos()
                }
                persistState(checkpoint.cutoffSeq)
            }
        }
    }
}
