package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.database.tables.AgentProgressTable as Progress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

data class AgentProgress(val readUpToSeq: Long = 0, val handledUpToSeq: Long = 0)

class AgentProgressRepository(
    private val database: Database,
    private val sequences: SequenceRepository,
) {
    suspend fun load(id: String): AgentProgress = withContext(Dispatchers.IO) {
        transaction(database) {
            Progress.selectAll().where { Progress.agentId eq id }.singleOrNull()?.let {
                AgentProgress(it[Progress.readUpToSeq], it[Progress.handledUpToSeq])
            } ?: AgentProgress()
        }
    }

    suspend fun reserveSnapshot(id: String): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            val seq = sequences.nextInTransaction()
            Progress.insertIgnore { it[agentId] = id }
            Progress.update({ Progress.agentId eq id }) { it[readUpToSeq] = seq - 1 }
            seq
        }
    }

    suspend fun markHandled(id: String, through: Long) = withContext(Dispatchers.IO) {
        transaction(database) {
            check(Progress.update({ Progress.agentId eq id }) { it[handledUpToSeq] = through } == 1)
        }
    }
}
