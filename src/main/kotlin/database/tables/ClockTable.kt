package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq

/**
 * 全局逻辑时钟，只有 `id = 1` 一行。
 *
 * 每次取号在同一事务里把 `last_seq` 加一并返回新值。所有进入上下文的条目都按这个序号排序，
 * 序号只表达条目进入各自时间线的先后，不携带墙上时间。
 */
object ClockTable : Table("clock") {
    val id = integer("id")
    val lastSeq = long("last_seq")

    override val primaryKey = PrimaryKey(id)

    init {
        check("clock_single_row") { id eq 1 }
    }
}
