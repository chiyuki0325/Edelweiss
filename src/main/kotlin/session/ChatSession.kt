package ink.chyk.edelweiss.session

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector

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
    private var projector = newProjector()

    val current: IntermediateContext get() = projector.snapshot()

    internal suspend fun restore() {
        val restored = newProjector()
        repository.load(chatId).forEach(restored::accept)
        projector = restored
    }

    internal fun applyEvent(event: ChatEvent) {
        projector.accept(event)
    }

    private fun newProjector(): Projector =
        if (projectionEnabled) FragileProjector(chatId) else AppendOnlyProjector(chatId)
}
