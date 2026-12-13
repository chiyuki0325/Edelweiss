package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 上下文压缩检查点表。
 *
 * 以 `agent_id` 为主键，同一个 agent 每次压缩原地覆写，保证表行数受限于 agent 数量、不随运行时间膨胀。
 */
object AgentCompactionsTable : Table("agent_compactions") {
    val agentId = varchar("agent_id", 128)
    val cutoffAtMs = long("cutoff_at_ms")
    val cutoffEventId = long("cutoff_event_id")
    val cutoffStepId = long("cutoff_step_id")
    val cutoffTaskCompletedAtMs = long("cutoff_task_completed_at_ms").nullable()
    val cutoffTaskId = long("cutoff_task_id").default(0L)
    val summary = text("summary")
    val chatTitle = text("chat_title").nullable()
    val usersJson = text("users_json")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(agentId)
}
