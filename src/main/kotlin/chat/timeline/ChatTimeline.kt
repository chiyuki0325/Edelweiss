package ink.chyk.edelweiss.chat.timeline

import ink.chyk.edelweiss.agent.timeline.Timeline
import ink.chyk.edelweiss.agent.timeline.TimelineEntry
import ink.chyk.edelweiss.agent.timeline.WorkMetadataRenderer
import ink.chyk.edelweiss.chat.MessageIdMapper
import ink.chyk.edelweiss.chat.model.ChatServiceAction
import ink.chyk.edelweiss.chat.model.ChatUser
import ink.chyk.edelweiss.llm.LlmMessage

/** 只为切点之后的记录建立消息索引。压缩时群名和成员信息单独保留。 */
class ChatTimeline(
    val chatId: String,
    private val renderer: ChatRenderer = ChatRenderer(),
) : Timeline {
    val messageIds = MessageIdMapper(chatId)
    private val nodes = LinkedHashMap<Long, Entry>()
    private val users = HashMap<String, ChatUser>()
    private val originals = HashMap<String, Long>()
    private val changes = HashMap<String, Long>()
    private val leadingProfiles = ArrayList<ChatUser>()
    private val announcedUsers = HashSet<String>()
    var compactedTitle: String? = null
        private set
    @Volatile var currentTitle: String? = null
        private set

    fun original(id: String): ChatNode? = originals[id]?.let(nodes::get)?.node
    fun latestChange(id: String): ChatNode? = changes[id]?.let(nodes::get)?.node
    fun user(id: String): ChatUser? = users[id]
    fun isUserAnnounced(id: String): Boolean = id in announcedUsers

    /** 当前窗口内仍可见的消息正文。已读后的变更独立存放，原消息保留模型读过的版本。 */
    fun currentMessage(id: String): MessageSnapshot? {
        val node = original(id) as? ChatNode.Message ?: return null
        if (node.deletedAt != null) return null
        val latest = latestChange(id)?.takeIf { it.seq > node.seq }
        if (latest is ChatNode.MessageDeleted) return null
        val edit = latest as? ChatNode.MessageEdited
        return MessageSnapshot(node.message.sender, edit?.content ?: node.message.content)
    }

    /** 按原消息的发送顺序选最近的外部消息。编辑改变正文，撤回让出名额。 */
    fun recentExternalMessages(limit: Int): List<MessageSnapshot> =
        nodes.sequencedValues().reversed().asSequence()
            .map { it.node }
            .filterIsInstance<ChatNode.Message>()
            .filterNot { it.message.isMyself || it.message.isSelfSent }
            .mapNotNull { currentMessage(it.message.messageId) }
            .take(limit)
            .toList()
            .asReversed()

    internal data class MessageActivity(val lastMessageAtMs: Long?, val pendingMessages: Int)

    internal fun messageActivity(handledUpToSeq: Long): MessageActivity {
        var latest: Long? = null
        var pending = 0
        for (entry in nodes.sequencedValues().reversed()) {
            val node = entry.node as? ChatNode.Message ?: continue
            if (node.message.isMyself || node.message.isSelfSent || node.deletedAt != null) continue
            if (latestChange(node.message.messageId) is ChatNode.MessageDeleted) continue
            if (latest == null) latest = node.receivedAt.toEpochMilliseconds()
            if (node.seq <= handledUpToSeq) break
            pending++
        }
        return MessageActivity(latest, pending)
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
        rebuildWindowUsers()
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
        val targetId = when (node) {
            is ChatNode.Message -> node.message.replyToMessageId
            is ChatNode.MessageEdited -> node.messageId
            is ChatNode.MessageDeleted -> node.messageId
            is ChatNode.Reaction -> node.reaction.messageId
            is ChatNode.Service -> (node.service.action as? ChatServiceAction.MessagePinned)?.messageId
            else -> null
        }
        // 条目在历史锁外渲染，引用目标可能已经被压缩。
        val targetSeq = targetId?.let(originals::get)
        nodes[node.seq] = Entry(node, renderer, messageIds, targetSeq)
        when (node) {
            is ChatNode.Message -> originals[node.message.messageId] = node.seq
            is ChatNode.BlockedMessage -> originals[node.messageId] = node.seq
            is ChatNode.MessageEdited -> changes[node.messageId] = node.seq
            is ChatNode.MessageDeleted -> changes[node.messageId] = node.seq
            is ChatNode.UserProfile -> announcedUsers += node.user.id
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
        rebuildWindowUsers()
    }

    /**
     * 按当前窗口内留存的条目重建头部用户资料和已宣告集合。
     *
     * 只在恢复和压缩时调用，窗口内新参与者通过行内 `UserProfile` 追加，不改动头部以保住前缀缓存。
     */
    private fun rebuildWindowUsers() {
        leadingProfiles.clear()
        announcedUsers.clear()
        for (entry in nodes.values) {
            when (val node = entry.node) {
                is ChatNode.UserProfile -> {
                    announcedUsers += node.user.id
                    users.putIfAbsent(node.user.id, node.user)
                }
                is ChatNode.UserUpdated -> {
                    if (announcedUsers.add(node.previousUser.id)) {
                        leadingProfiles += node.previousUser
                    }
                    users.putIfAbsent(node.currentUser.id, node.currentUser)
                }
                is ChatNode.Message -> {
                    if (node.message.isSelfSent) continue
                    val sender = node.message.sender ?: continue
                    if (announcedUsers.add(sender.id)) {
                        leadingProfiles += sender
                    }
                    users.putIfAbsent(sender.id, sender)
                }
                else -> Unit
            }
        }
    }

    /** 当前窗口头部的元信息条目，携带会话 ID、压缩切点处冻结的群名以及窗口内已存在用户的资料。 */
    fun leadingEntries(): List<TimelineEntry> = buildList {
        add(MetaEntry(chatId, compactedTitle, renderer))
        for (user in leadingProfiles) {
            add(LeadingUserProfileEntry(user, renderer))
        }
    }

    override fun entries(): List<TimelineEntry> = nodes.values.filterNot {
        val node = it.node
        node is ChatNode.Message && node.message.isSelfSent
    }

    class MetaEntry internal constructor(
        val chatId: String,
        val chatName: String?,
        private val renderer: ChatRenderer,
    ) : TimelineEntry {
        override val seq: Long = 0L
        override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOf(renderer.renderMeta(chatId, chatName))
    }

    class LeadingUserProfileEntry internal constructor(
        val user: ChatUser,
        private val renderer: ChatRenderer,
    ) : TimelineEntry {
        override val seq: Long = 0L
        override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOf(renderer.renderUserProfile(user))
    }

    class Entry internal constructor(
        val node: ChatNode,
        private val renderer: ChatRenderer,
        private val messageIds: MessageIdMapper,
        private val targetSeq: Long?,
    ) : TimelineEntry {
        override val seq = node.seq
        override fun toMessages(renderMetadata: WorkMetadataRenderer): List<LlmMessage> = listOfNotNull(renderer.render(node, messageIds, targetSeq))
    }
}
