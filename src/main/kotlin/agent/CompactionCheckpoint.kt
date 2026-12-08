package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.projector.ContextUser
import kotlin.time.Instant

/**
 * 一次上下文压缩落盘的检查点（每个 agent 一条，后续压缩原地覆写，不膨胀）。
 *
 * [cutoffEventId] 和 [cutoffStepId] 分别是 `chat_events` 和 `agent_steps` 的数据库自增 ID 游标：
 * 冷启动与运行期重置投影时只回放大于游标的新记录，不再全量回放历史。
 * [chatTitle] 与 [users] 记录截断时刻投影器的轻量种子，确保跨压缩/跨重启后群名与改名检测不断档。
 */
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffAt: Instant,
    val cutoffEventId: Long,
    val cutoffStepId: Long,
    val summary: String,
    val chatTitle: String? = null,
    val users: Map<String, ContextUser> = emptyMap(),
    val updatedAt: Instant,
)
