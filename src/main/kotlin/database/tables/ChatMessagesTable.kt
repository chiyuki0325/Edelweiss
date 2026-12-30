package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/** 消息的稳定身份与当前状态。原文和各版附件保存在对应的 chat_events 里。 */
object ChatMessagesTable : Table("chat_messages") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val platformId = text("platform_message_id")
    val original = long("original_event_id").nullable()
    val content = long("content_event_id").nullable()
    val deleted = long("deleted_event_id").nullable()
    val isMyself = bool("is_myself").default(false)
    val isSelfSent = bool("is_self_sent").default(false)
    val isAssociatedChannelPost = bool("is_associated_channel_post").default(false)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(chatId, platformId)
        index(false, chatId, original)
    }
}
