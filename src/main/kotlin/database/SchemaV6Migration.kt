package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.chat.persistence.ChatTimelineFts
import java.sql.Connection

/** v5 -> v6：为 `chat_timeline.text` 建立 FTS5 索引并回填存量记录。 */
internal fun migrateToV6(connection: Connection) {
    ChatTimelineFts.create(connection)
    if ("chat_timeline" in connection.userTableNames()) {
        ChatTimelineFts.rebuild(connection)
    }
    connection.executeSql("PRAGMA user_version = 6")
}
