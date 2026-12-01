package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object OneBotInboxTable : Table("onebot_inbox") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val receivedAtMs = long("received_at_ms")
    val raw = text("raw")
    val retryAtMs = long("retry_at_ms").default(0)
    val failures = integer("failures").default(0)
    val lastError = text("last_error").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, chatId, retryAtMs, id)
    }
}
