package ink.chyk.edelweiss.session

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.context.AppendOnlyChatContext
import ink.chyk.edelweiss.context.ChatContext
import ink.chyk.edelweiss.context.IntermediateContext
import ink.chyk.edelweiss.context.ProjectingChatContext

/**
 * 持有一个聊天的最新上下文。分发器在启动时恢复历史，运行期间由该聊天的队列独占写入。
 * TODO：此处还没有进行详细设计，目前该类为纯 AI 生成
 * */
class ChatSession(
    val adapter: Adapter,
    private val repository: ChatEventRepository,
    private val projectionEnabled: Boolean = true,
) {
    val chatId: String get() = adapter.chatId

    @Volatile
    private var context = newContext()

    val current: IntermediateContext get() = context.snapshot()

    internal suspend fun restore() {
        val restored = newContext()
        repository.load(chatId).forEach(restored::accept)
        context = restored
    }

    internal fun applyEvent(event: ChatEvent) {
        context.accept(event)
    }

    private fun newContext(): ChatContext =
        if (projectionEnabled) ProjectingChatContext(chatId) else AppendOnlyChatContext(chatId)
}
