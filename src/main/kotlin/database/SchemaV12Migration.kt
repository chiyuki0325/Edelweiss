package ink.chyk.edelweiss.database

import java.sql.Connection

/** v10 没有 task_basis，v11 的后台任务和子代理消息已带有这个字段。 */
internal fun migrateToV12(connection: Connection) {
    for (table in listOf("background_tasks", "agent_messages")) {
        val columns = connection.columnNames(table)
        if (columns.isEmpty() || "metadata" in columns) continue
        val fields = listOf("original_motivation", "intention", "task_basis").filter { it in columns }
        connection.executeSql("ALTER TABLE $table ADD COLUMN metadata TEXT NOT NULL DEFAULT '{}'")
        if (fields.isEmpty()) continue
        val pairs = fields.joinToString { "'$it', $it" }
        connection.executeSql("UPDATE $table SET metadata = json_patch('{}', json_object($pairs))")
        for (field in fields) connection.executeSql("ALTER TABLE $table DROP COLUMN $field")
    }
    if ("payload" in connection.columnNames("runtime_events")) {
        connection.executeSql(
            """
            UPDATE runtime_events
            SET payload = json_set(
                json_remove(payload, '$.original_motivation', '$.intention', '$.task_basis'),
                '$.metadata', json_patch('{}', json_object(
                    'original_motivation', json_extract(payload, '$.original_motivation'),
                    'intention', json_extract(payload, '$.intention'),
                    'task_basis', json_extract(payload, '$.task_basis')
                ))
            )
            WHERE type = 'task_still_running' AND json_valid(payload) AND json_type(payload, '$.metadata') IS NULL
            """.trimIndent(),
        )
    }
}
