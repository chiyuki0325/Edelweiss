package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ChatsTable : Table("chats") {
    val chatId = text("chat_id")
    val currentTitle = text("current_title").nullable()
    val offline = bool("offline").default(false)
    override val primaryKey = PrimaryKey(chatId)
}

object ChatUsersTable : Table("chat_users") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val userId = text("user_id")
    val displayName = text("display_name")
    val username = text("username").nullable()
    val isBot = bool("is_bot")
    val tag = text("tag").nullable()
    val role = text("role").nullable()
    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(chatId, userId)
    }
}
