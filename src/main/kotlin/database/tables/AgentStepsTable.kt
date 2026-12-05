package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * agent step journal 的持久化形态。
 *
 * 每个 step 一行；PENDING 行在工具执行前写入，COMPLETED 行在工具结果补齐后更新。
 * entries 保存模型输出和工具结果的 JSON，时间列使用 Unix 毫秒。
 */
object AgentStepsTable : Table("agent_steps") {
    val id = long("id").autoIncrement()
    val agentId = text("agent_id")
    val stepStartedAtMs = long("step_started_at_ms")
    val committedAtMs = long("committed_at_ms").nullable()
    val status = text("status")
    val entries = text("entries")
    val inputTokens = long("input_tokens")
    val outputTokens = long("output_tokens")
    val modelName = text("model_name")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, stepStartedAtMs, id)
    }
}
