package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 上下文压缩检查点表。
 *
 * 以 `agent_id` 为主键，同一个 agent 每次压缩原地覆写，保证表行数受限于 agent 数量、不随运行时间膨胀。
 * `cursors_json` 与 `states_json` 都按时间线 key 索引
 *
 * 聊天投影的 `{ chatTitle, users }` 作为 `"chat_events"` 对应的状态种子存在 `states_json` 里，`agent` 层不感知聊天字段。
 */
object AgentCompactionsTable : Table("agent_compactions") {
    val agentId = varchar("agent_id", 128)
    val cutoffAtMs = long("cutoff_at_ms")
    val cursorsJson = text("cursors_json")
    val statesJson = text("states_json")
    val summary = text("summary")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(agentId)
}
