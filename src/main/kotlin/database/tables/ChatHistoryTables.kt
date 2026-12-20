package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.isNotNull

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

/**
 * 聊天时间线持久化投影表。
 *
 * 高频筛选、分组与关联字段提取为实体列，富文本内容树、附件及其他类型特有字段以差集形式留在 [ext]，
 * 两者通过 `ChatNodeMapping` 双向无损转换；[text] 是仅供检索与展示的派生纯文本。
 */
object ChatTimelineTable : Table("chat_timeline") {
    val seq = long("seq")
    val chatId = text("chat_id")
    val kind = text("kind")

    val receivedAtNs = long("received_at_ns")
    val occurredAtNs = long("occurred_at_ns")

    val messageId = text("message_id").nullable()

    val senderId = text("sender_id").nullable()
    val senderName = text("sender_name").nullable()
    val senderUsername = text("sender_username").nullable()
    val senderIsBot = bool("sender_is_bot").nullable()

    val replyToMessageId = text("reply_to_message_id").nullable()

    val text = text("text").nullable()
    val ext = text("ext")

    override val primaryKey = PrimaryKey(seq)

    init {
        index("chat_timeline_chat_id_seq", false, chatId, seq)
        index("chat_timeline_chat_id_message_id_seq", false, chatId, messageId, seq)
        index("chat_timeline_chat_id_sender_id_seq", false, chatId, senderId, seq)
        index("chat_timeline_chat_id_occurred_at_ns_seq", false, chatId, occurredAtNs, seq)
        index(
            customIndexName = "chat_timeline_chat_id_reply_to_message_id_seq",
            isUnique = false,
            columns = arrayOf(chatId, replyToMessageId, seq),
        ) {
            replyToMessageId.isNotNull()
        }
    }
}
