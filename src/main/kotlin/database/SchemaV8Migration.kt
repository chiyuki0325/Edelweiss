package ink.chyk.edelweiss.database

import java.sql.Connection

/** v7 -> v8：旧后台任务保留原有的 intention，新增的 original_motivation 留空。 */
internal fun migrateToV8(connection: Connection) {
    val columns = connection.columnNames("background_tasks")
    if (columns.isNotEmpty() && "original_motivation" !in columns) {
        connection.executeSql("ALTER TABLE background_tasks ADD COLUMN original_motivation TEXT")
    }
    connection.executeSql("PRAGMA user_version = 8")
}
