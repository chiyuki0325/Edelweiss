package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object OneBotInboxTable : Table("onebot_inbox") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val receivedAtNs = long("received_at_ns")
    val raw = text("raw")
    val retryAtNs = long("retry_at_ns").default(0)
    val failures = integer("failures").default(0)
    val lastError = text("last_error").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, chatId, id)
    }
}
