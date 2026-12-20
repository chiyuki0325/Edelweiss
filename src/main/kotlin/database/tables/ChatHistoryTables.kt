package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ChatsTable : Table("chats") {
    val chatId = text("chat_id")
    val compactedTitle = text("compacted_title").nullable()
    val currentTitle = text("current_title").nullable()
    val offline = bool("offline").default(false)
    override val primaryKey = PrimaryKey(chatId)
}

object ChatUsersTable : Table("chat_users") {
    val chatId = text("chat_id")
    val userId = text("user_id")
    val displayName = text("display_name")
    val username = text("username").nullable()
    val isBot = bool("is_bot")
    val tag = text("tag").nullable()
    val role = text("role").nullable()
    override val primaryKey = PrimaryKey(chatId, userId)
}

object ChatTimelineTable : Table("chat_timeline") {
    val seq = long("seq")
    val chatId = text("chat_id")
    val messageId = text("message_id").nullable()
    val kind = text("kind")
    val receivedAtMs = long("received_at_ms")
    val occurredAtMs = long("occurred_at_ms")
    val text = text("text").nullable()
    val payload = text("payload")
    override val primaryKey = PrimaryKey(seq)

    init {
        index(false, chatId, seq)
        index(false, chatId, messageId, kind, seq)
    }
}
