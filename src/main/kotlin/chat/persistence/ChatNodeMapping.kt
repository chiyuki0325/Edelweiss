package ink.chyk.edelweiss.chat.persistence

import ink.chyk.edelweiss.chat.timeline.ChatNode
import ink.chyk.edelweiss.database.ColumnConverters
import ink.chyk.edelweiss.database.ColumnMapping
import ink.chyk.edelweiss.database.ColumnMappingScope
import ink.chyk.edelweiss.database.columnMapping
import ink.chyk.edelweiss.database.tables.ChatTimelineTable as Nodes

/**
 * [ChatNode] 与 `chat_timeline` 之间的双向列映射。
 *
 * 提取常用于筛选、排序、分组和关联的通用字段；富文本正文树、附件、撤回时间、用户头衔与角色、
 * reaction/service 特有字段以及回复预览留在 `ext`，供无损恢复。
 */
internal val ChatNodeMapping: ColumnMapping<ChatNode> = columnMapping(
    extColumn = Nodes.ext,
    nullableColumns = listOf(
        Nodes.messageId,
        Nodes.senderId,
        Nodes.senderName,
        Nodes.senderUsername,
        Nodes.senderIsBot,
        Nodes.replyToMessageId,
    ),
) {
    val kind = field("type", Nodes.kind)

    field("seq", Nodes.seq)
    field("receivedAt", Nodes.receivedAtNs, ColumnConverters.instantNanos)
    field("occurredAt", Nodes.occurredAtNs, ColumnConverters.instantNanos)

    when (kind) {
        "message" -> {
            child("message") {
                field("messageId", Nodes.messageId)
                field("replyToMessageId", Nodes.replyToMessageId)
                child("sender") {
                    senderFields()
                }
            }
        }

        "message_edited" -> {
            field("messageId", Nodes.messageId)
            child("sender") {
                senderFields()
            }
        }

        "message_deleted", "blocked_message" -> {
            field("messageId", Nodes.messageId)
        }

        "reaction" -> {
            child("reaction") {
                field("messageId", Nodes.messageId)
                child("sender") {
                    senderFields()
                }
            }
        }

        "service" -> {
            child("service") {
                child("actor") {
                    senderFields()
                }
            }
        }

        "user_profile" -> {
            child("user") {
                senderFields()
            }
        }

        "user_updated" -> {
            child("currentUser") {
                senderFields()
            }
        }

        else -> error("Unknown chat node kind: $kind")
    }
}

private fun ColumnMappingScope.senderFields() {
    field("id", Nodes.senderId)
    field("displayName", Nodes.senderName)
    field("username", Nodes.senderUsername)
    field("isBot", Nodes.senderIsBot)
}
