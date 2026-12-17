package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.agent.TimelineCursor
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere

/** 追加 `seqColumn > cursor` 的游标条件；[cursor] 为 null 时保持原查询不变。 */
@JvmName("andAfterCursorNonNull")
internal fun Query.andAfterCursor(
    seqColumn: Column<Long>,
    cursor: TimelineCursor?,
): Query = apply {
    if (cursor != null) {
        andWhere { seqColumn greater cursor.seq }
    }
}

/** 适用于完成序号可空的表（如运行中尚未写入 `completed_seq` 的后台任务表）。 */
@JvmName("andAfterCursorNullable")
internal fun Query.andAfterCursor(
    seqColumn: Column<Long?>,
    cursor: TimelineCursor?,
): Query = apply {
    if (cursor != null) {
        andWhere { seqColumn greater cursor.seq }
    }
}
