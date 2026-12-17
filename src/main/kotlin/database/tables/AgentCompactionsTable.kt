package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 上下文压缩检查点表。
 *
 * 以 `agent_id` 为主键，同一个 agent 每次压缩原地覆写，保证表行数受限于 agent 数量、不随运行时间膨胀。
 * `cutoff_seq` 是这次压进摘要的最后一条记录的序号，`cursors_json` 按时间线 key 记录各自压到的序号，
 * `states_json` 按同一套 key 存放派生状态种子。
 *
 * 聊天投影的 `{ chatTitle, users }` 作为 `"chat_events"` 对应的状态种子存在 `states_json` 里，`agent` 层不感知聊天字段。
 */
object AgentCompactionsTable : Table("agent_compactions") {
    val agentId = varchar("agent_id", 128)
    val cutoffSeq = long("cutoff_seq")
    val cursorsJson = text("cursors_json")
    val statesJson = text("states_json")
    val summary = text("summary")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(agentId)
}
