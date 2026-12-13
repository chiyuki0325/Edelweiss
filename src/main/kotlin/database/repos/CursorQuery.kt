package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.agent.TimelineCursor
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere

/** 追加 `(atMsColumn, idColumn) > cursor` 的复合游标条件；[cursor] 为 null 时保持原查询不变。 */
@JvmName("andAfterCursorNonNull")
internal fun Query.andAfterCursor(
    atMsColumn: Column<Long>,
    idColumn: Column<Long>,
    cursor: TimelineCursor?,
): Query = apply {
    if (cursor != null) {
        andWhere {
            (atMsColumn greater cursor.atMs) or
                ((atMsColumn eq cursor.atMs) and (idColumn greater cursor.id))
        }
    }
}

/** 适用于时间戳列可空的表（如运行中尚未写入 `completed_at_ms` 的后台任务表）。 */
@JvmName("andAfterCursorNullable")
internal fun Query.andAfterCursor(
    atMsColumn: Column<Long?>,
    idColumn: Column<Long>,
    cursor: TimelineCursor?,
): Query = apply {
    if (cursor != null) {
        andWhere {
            (atMsColumn greater cursor.atMs) or
                ((atMsColumn eq cursor.atMs) and (idColumn greater cursor.id))
        }
    }
}
