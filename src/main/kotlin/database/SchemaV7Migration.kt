package ink.chyk.edelweiss.database

import java.sql.Connection

/** v6 -> v7：创建 `runtime_events` 表与 `(agent_id, seq)` 索引，用于持久化系统唤醒事件时间线。 */
internal fun migrateToV7(connection: Connection) {
    connection.executeSql(
        """
        CREATE TABLE IF NOT EXISTS runtime_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            seq BIGINT NOT NULL,
            agent_id TEXT NOT NULL,
            type TEXT NOT NULL,
            payload TEXT NOT NULL,
            at_ns BIGINT NOT NULL
        )
        """.trimIndent(),
    )
    connection.executeSql(
        "CREATE INDEX IF NOT EXISTS runtime_events_agent_id_seq ON runtime_events (agent_id, seq)",
    )
    connection.executeSql("PRAGMA user_version = 7")
}
