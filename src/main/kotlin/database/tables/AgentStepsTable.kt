package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * agent step journal 的持久化形态。
 *
 * 每个 step 一行；PENDING 行在工具执行前写入，COMPLETED 行在工具结果补齐后更新。
 * [entries] 保存模型输出和工具结果的 JSON，[text] 保存 assistant 普通文本的派生拼接，供统一时间线浏览。
 * 时间列使用 Unix 纳秒，只用于审计和展示；时间线顺序由 `seq` 决定，它在 step 开始时的快照里预先占好。
 */
object AgentStepsTable : Table("agent_steps") {
    val id = long("id").autoIncrement()
    val seq = long("seq")
    val agentId = text("agent_id")
    val stepStartedAtNs = long("step_started_at_ns")
    val committedAtNs = long("committed_at_ns").nullable()
    val status = text("status")
    val entries = text("entries")
    val text = text("text").nullable()
    val inputTokens = long("input_tokens")
    val outputTokens = long("output_tokens")
    val modelName = text("model_name")
    val ext = text("ext").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, seq)
    }
}
