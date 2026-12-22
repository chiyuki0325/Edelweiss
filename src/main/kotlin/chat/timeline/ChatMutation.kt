package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatUser
import kotlinx.serialization.Serializable

/** 同一次投影的落库和内存更新共用这一份变更。 */
@Serializable
data class ChatMutation(
    val appended: List<ChatNode> = emptyList(),
    val replaced: List<ChatNode> = emptyList(),
    val removed: List<Long> = emptyList(),
    val user: ChatUser? = null,
    val title: String? = null,
) {
    /** 成员改名时同一次投影还会追加改名记录，只有新增的消息交给会话判断是否入队。 */
    val newMessage: ChatNode.Message? get() = appended.filterIsInstance<ChatNode.Message>().singleOrNull()
}
