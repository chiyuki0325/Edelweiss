package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ChatEventsTable : Table("chat_events") {
    val id = long("id").autoIncrement()
    val seq = long("seq")
    val chatId = text("chat_id")
    val messageId = text("message_id").nullable()
    val receivedAtMs = long("received_at_ms")
    val occurredAtMs = long("occurred_at_ms")
    val text = text("text").nullable()
    val payload = text("payload")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, chatId, seq)
        index("chat_events_chat_id_message_id", false, chatId, messageId)
    }
}
