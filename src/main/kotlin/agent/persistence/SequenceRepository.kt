package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.agent.timeline.Sequencer
import ink.chyk.edelweiss.database.tables.ClockTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** 从 `clock` 表发号。序号与事件写入同事务提交时，提交顺序与序号顺序一致。 */
class SequenceRepository(
    private val database: Database,
) : Sequencer {
    val progress = AgentProgressRepository(database, this)

    /** 单独取号。持久化快照的占号与已读位置由 [AgentProgressRepository] 一起提交。 */
    override suspend fun next(): Long = withContext(Dispatchers.IO) {
        transaction(database) { nextInTransaction() }
    }

    /** 必须在调用方已开启的事务里执行，让取号与业务写入一起提交或回滚。 */
    fun nextInTransaction(): Long {
        ClockTable.update({ ClockTable.id eq 1 }) {
            it.update(ClockTable.lastSeq, ClockTable.lastSeq + 1L)
        }
        return ClockTable.selectAll()
            .where { ClockTable.id eq 1 }
            .single()[ClockTable.lastSeq]
    }
}
