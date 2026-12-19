package ink.chyk.edelweiss.projector

import ink.chyk.edelweiss.adapter.models.ChatServiceAction
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.agent.Timeline
import ink.chyk.edelweiss.agent.TimelineEntry
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.renderer.Renderer

/** 只为切点之后的记录建立消息索引。压缩时群名和成员信息单独保留。 */
class ChatTimeline(
    val chatId: String,
    private val renderer: Renderer = Renderer(),
) : Timeline {
    private val nodes = LinkedHashMap<Long, Entry>()
    private val users = HashMap<String, ChatUser>()
    private val originals = HashMap<String, Long>()
    private val changes = HashMap<String, Long>()
    var compactedTitle: String? = null
        private set
    var currentTitle: String? = null
        private set

    fun original(id: String): ContextNode? = originals[id]?.let(nodes::get)?.node
    fun latestChange(id: String): ContextNode? = changes[id]?.let(nodes::get)?.node
    fun user(id: String): ChatUser? = users[id]

    fun preview(id: String): MessageSnapshot? {
        val node = original(id) as? ContextNode.Message ?: return null
        if (node.deletedAt != null) return null
        val latest = latestChange(id)?.takeIf { it.seq > node.seq }
        if (latest is ContextNode.MessageDeleted) return null
        val edit = latest as? ContextNode.MessageEdited
        return MessageSnapshot(node.message.sender, edit?.content ?: node.message.content)
    }

    fun snapshot() = IntermediateContext(chatId, nodes.values.map { it.node }, currentTitle)

    fun restore(
        history: List<ContextNode>,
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

    private fun put(node: ContextNode) {
        nodes[node.seq] = Entry(node, renderer)
        when (node) {
            is ContextNode.Message -> originals[node.message.messageId] = node.seq
            is ContextNode.BlockedMessage -> originals[node.messageId] = node.seq
            is ContextNode.MessageEdited -> changes[node.messageId] = node.seq
            is ContextNode.MessageDeleted -> changes[node.messageId] = node.seq
            else -> Unit
        }
    }

    private fun unindex(node: ContextNode) {
        when (node) {
            is ContextNode.Message -> originals.remove(node.message.messageId, node.seq)
            is ContextNode.BlockedMessage -> originals.remove(node.messageId, node.seq)
            is ContextNode.MessageEdited -> changes.remove(node.messageId, node.seq)
            is ContextNode.MessageDeleted -> changes.remove(node.messageId, node.seq)
            else -> Unit
        }
    }

    fun titleAt(cutoffSeq: Long): String? {
        var title = compactedTitle
        for (entry in nodes.values) {
            val node = entry.node
            if (node.seq > cutoffSeq) break
            val action = (node as? ContextNode.Service)?.service?.action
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
        node is ContextNode.Message && node.message.isSelfSent
    }

    private class Entry(val node: ContextNode, val renderer: Renderer) : TimelineEntry {
        override val seq = node.seq
        override fun toMessages(): List<LlmMessage> = renderer.renderNode(node)?.toMessages().orEmpty()
    }
}
