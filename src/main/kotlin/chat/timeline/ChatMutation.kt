package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.chat.model.ChatUser

/** 同一次投影的落库和内存更新共用这一份变更。 */
data class ChatMutation(
    val appended: List<ChatNode> = emptyList(),
    val replaced: List<ChatNode> = emptyList(),
    val removed: List<Long> = emptyList(),
    val user: ChatUser? = null,
    val title: String? = null,
) {
    /** 同时追加改名和消息时，只有消息的序号用于调度。 */
    val messageSeq: Long? get() = appended.singleOrNull { it is ChatNode.Message }?.seq
}
