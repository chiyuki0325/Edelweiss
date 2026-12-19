package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.llm.LlmMessage

/** 只为切点之后的记录建立消息索引。压缩时群名和成员信息单独保留。 */
class ChatTimeline(
    val chatId: String,
    private val renderer: ChatRenderer = ChatRenderer(),
) : Timeline {
    private val nodes = LinkedHashMap<Long, Entry>()
    private val users = HashMap<String, ChatUser>()
    private val originals = HashMap<String, Long>()
    private val changes = HashMap<String, Long>()
    var compactedTitle: String? = null
        private set
    var currentTitle: String? = null
        private set

    fun original(id: String): ChatNode? = originals[id]?.let(nodes::get)?.node
    fun latestChange(id: String): ChatNode? = changes[id]?.let(nodes::get)?.node
    fun user(id: String): ChatUser? = users[id]

    fun preview(id: String): MessageSnapshot? {
        val node = original(id) as? ChatNode.Message ?: return null
        if (node.deletedAt != null) return null
        val latest = latestChange(id)?.takeIf { it.seq > node.seq }
        if (latest is ChatNode.MessageDeleted) return null
        val edit = latest as? ChatNode.MessageEdited
        return MessageSnapshot(node.message.sender, edit?.content ?: node.message.content)
    }

    fun snapshot(): List<ChatNode> = nodes.values.map { it.node }

    fun restore(
        history: List<ChatNode>,
        members: Collection<ChatUser>,
        stableTitle: String?,
        title: String?,
    ) {
        nodes.clear()
        originals.clear()
        changes.clear()
        users.clear()
        members.associateByTo(users) { it.id }
        history.forEach(::put)
        compactedTitle = stableTitle
        currentTitle = title
    }

    fun apply(mutation: ChatMutation) {
        mutation.removed.forEach { seq -> nodes.remove(seq)?.node?.let(::unindex) }
        mutation.replaced.forEach(::put)
        mutation.appended.forEach(::put)
        mutation.user?.let { users[it.id] = it }
        mutation.title?.let {
            currentTitle = it
            if (compactedTitle == null) compactedTitle = it
        }
    }

    private fun put(node: ChatNode) {
        nodes[node.seq] = Entry(node, renderer)
        when (node) {
            is ChatNode.Message -> originals[node.message.messageId] = node.seq
            is ChatNode.BlockedMessage -> originals[node.messageId] = node.seq
            is ChatNode.MessageEdited -> changes[node.messageId] = node.seq
            is ChatNode.MessageDeleted -> changes[node.messageId] = node.seq
            else -> Unit
        }
    }

    private fun unindex(node: ChatNode) {
        when (node) {
            is ChatNode.Message -> originals.remove(node.message.messageId, node.seq)
            is ChatNode.BlockedMessage -> originals.remove(node.messageId, node.seq)
            is ChatNode.MessageEdited -> changes.remove(node.messageId, node.seq)
            is ChatNode.MessageDeleted -> changes.remove(node.messageId, node.seq)
            else -> Unit
        }
    }

    fun titleAt(cutoffSeq: Long): String? {
        var title = compactedTitle
        for (entry in nodes.values) {
            val node = entry.node
            if (node.seq > cutoffSeq) break
            val action = (node as? ChatNode.Service)?.service?.action
            if (action is ChatServiceAction.ChatRenamed) title = action.newTitle
        }
        return title
    }

    override fun compact(cutoffSeq: Long) {
        compactedTitle = titleAt(cutoffSeq)
        val iterator = nodes.values.iterator()
        while (iterator.hasNext()) {
            val node = iterator.next().node
            if (node.seq > cutoffSeq) break
            unindex(node)
            iterator.remove()
        }
    }

    override fun entries(): List<TimelineEntry> = nodes.values.filterNot {
        val node = it.node
        node is ChatNode.Message && node.message.isSelfSent
    }

    private class Entry(val node: ChatNode, val renderer: ChatRenderer) : TimelineEntry {
        override val seq = node.seq
        override fun toMessages(): List<LlmMessage> = listOfNotNull(renderer.render(node))
    }
}
