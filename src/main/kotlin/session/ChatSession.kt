package ink.chyk.edelweiss.session

import ink.chyk.edelweiss.adapter.Adapter
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.agent.CompactionCheckpoint
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.ContextUser
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.IntermediateContext
import ink.chyk.edelweiss.projector.Projector

/**
 * 持有一个聊天的最新上下文。分发器在启动时从最近一次压缩游标恢复历史，运行期间由该聊天的队列独占写入。
 * TODO：此处还没有进行详细设计，目前该类为纯 AI 生成
 */
class ChatSession(
    val adapter: Adapter,
    private val repository: ChatEventRepository,
    private val compactions: AgentCompactionRepository? = null,
    val projectionEnabled: Boolean = true,
) {
    val chatId: String get() = adapter.chatId
    val agentId: String get() = "chat:$chatId"

    private val projectorLock = Any()
    private var rebuilding = false
    private val pendingDuringRebuild = mutableListOf<ChatEvent>()

    @Volatile
    private var projector = newProjector()

    val current: IntermediateContext get() = projector.snapshot()

    internal suspend fun restore() {
        val checkpoint = compactions?.load(agentId)
        rebuild(checkpoint)
    }

    /** 压缩检查点写盘后重建内存投影器，丢弃游标前的旧节点并与重启恢复路径保持完全一致。 */
    suspend fun applyCompaction(checkpoint: CompactionCheckpoint) {
        rebuild(checkpoint)
    }

    internal fun applyEvent(event: ChatEvent) {
        synchronized(projectorLock) {
            projector.accept(event)
            if (rebuilding) {
                pendingDuringRebuild += event
            }
        }
    }

    private suspend fun rebuild(checkpoint: CompactionCheckpoint?) {
        synchronized(projectorLock) {
            rebuilding = true
            pendingDuringRebuild.clear()
        }
        try {
            val restored = newProjector(
                initialTitle = checkpoint?.chatTitle,
                initialUsers = checkpoint?.users.orEmpty(),
            )
            val afterEventId = checkpoint?.cutoffEventId ?: 0L
            val loaded = repository.loadAfter(chatId, afterEventId)
            loaded.forEach { restored.accept(it.event) }
            val loadedEvents = loaded.mapTo(HashSet(loaded.size)) { it.event }
            synchronized(projectorLock) {
                for (liveEvent in pendingDuringRebuild) {
                    if (liveEvent !in loadedEvents) restored.accept(liveEvent)
                }
                pendingDuringRebuild.clear()
                rebuilding = false
                projector = restored
            }
        } catch (error: Throwable) {
            synchronized(projectorLock) {
                pendingDuringRebuild.clear()
                rebuilding = false
            }
            throw error
        }
    }

    private fun newProjector(
        initialTitle: String? = null,
        initialUsers: Map<String, ContextUser> = emptyMap(),
    ): Projector = if (projectionEnabled) {
        FragileProjector(chatId, initialTitle, initialUsers)
    } else {
        AppendOnlyProjector(chatId, initialTitle, initialUsers)
    }
}
