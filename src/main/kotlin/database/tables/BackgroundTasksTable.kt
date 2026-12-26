package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 后台任务的持久化表，按 `agent_id` 归属。
 *
 * 只有超过前台等待阈值、真正转入后台的工具调用才会落表；前台直接跑完的调用不产生记录。
 * 任务结束后原地更新终态与摘要，同时作为 `AgentContext` 的独立外部时间线数据源，
 * 避免把内部任务事件混进聊天消息的 `chat_events` 表。
 */
object BackgroundTasksTable : Table("background_tasks") {
    val taskBasis = text("task_basis").nullable()
    val id = long("id").autoIncrement()
    val completedSeq = long("completed_seq").nullable()
    val agentId = text("agent_id")
    val toolName = text("tool_name")
    val originalMotivation = text("original_motivation").nullable()
    val intention = text("intention").nullable()
    val status = text("status")
    val startedAtNs = long("started_at_ns")
    val completedAtNs = long("completed_at_ns").nullable()
    val finalSummary = text("final_summary").nullable()
    val outputPath = text("output_path").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, status, id)
        index(false, agentId, completedSeq)
    }
}
