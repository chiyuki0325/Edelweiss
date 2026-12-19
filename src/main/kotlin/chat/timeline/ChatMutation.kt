package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatUser

/** 同一次投影的落库和内存更新共用这一份变更。 */
data class ChatMutation(
    val appended: List<ChatNode> = emptyList(),
    val replaced: List<ChatNode> = emptyList(),
    val removed: List<Long> = emptyList(),
    val user: ChatUser? = null,
    val title: String? = null,
)
