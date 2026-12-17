package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.agent.Sequencer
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
    /** 单独取号，用于没有业务写入可搭的场合，例如持久化 agent 的快照提前占位。 */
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
