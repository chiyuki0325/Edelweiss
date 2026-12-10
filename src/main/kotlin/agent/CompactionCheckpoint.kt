package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.projector.ContextUser
import kotlin.time.Instant

/**
 * 一次上下文压缩落盘的检查点（每个 agent 一条，后续压缩原地覆写，不膨胀）。
 *
 * [cutoffEventId] 与 [cutoffStepId] 分别是 `chat_events` 和 `agent_steps` 的自增 ID 游标；
 * 后台任务的完成顺序与启动 ID 顺序无关，因此用 ([cutoffTaskCompletedAt], [cutoffTaskId]) 复合游标
 * 按完成时间推进，避免先启动、后完成的慢任务被更大的已压缩任务 ID 永久过滤掉。
 * [chatTitle] 与 [users] 记录截断时刻投影器的轻量种子，确保跨压缩/跨重启后群名与改名检测不断档。
 */
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffAt: Instant,
    val cutoffEventId: Long,
    val cutoffStepId: Long,
    val cutoffTaskCompletedAt: Instant? = null,
    val cutoffTaskId: Long = 0L,
    val summary: String,
    val chatTitle: String? = null,
    val users: Map<String, ContextUser> = emptyMap(),
    val updatedAt: Instant,
)
