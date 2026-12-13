package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 每个 chat 的运行模式表。
 *
 * 以 `chat_id` 为主键，状态变化时原地覆写，行数受限于 chat 数量。
 */
object ChatModesTable : Table("chat_modes") {
    val chatId = text("chat_id")
    val offline = bool("offline")

    override val primaryKey = PrimaryKey(chatId)
}
