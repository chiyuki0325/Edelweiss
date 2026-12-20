package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ChatEventsTable : Table("chat_events") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val messageId = text("message_id").nullable()
    val receivedAtNs = long("received_at_ns")
    val occurredAtNs = long("occurred_at_ns")
    val payload = text("payload")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, chatId, id)
        index("chat_events_chat_id_message_id", false, chatId, messageId)
    }
}
