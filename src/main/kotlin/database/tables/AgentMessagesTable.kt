package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * agent 收件箱消息表。
 *
 * 每条消息按 `(from_agent, to_agent, type, content)` 保存；`seq` 与聊天事件、后台任务和 step 共用全局时钟序号，
 * `at_ns` 是写入时的墙上时间，只用于渲染和排查。子代理 id 是 `sa-{task 消息主键}`，
 * 归属由 `from_agent = 持有者 id 且 type = 'task'` 的 `to_agent` 表达。
 */
object AgentMessagesTable : Table("agent_messages") {
    val taskBasis = text("task_basis").nullable()
    val id = long("id").autoIncrement()
    val seq = long("seq")
    val fromAgent = text("from_agent")
    val toAgent = text("to_agent")
    val type = text("type")
    val content = text("content")
    val atNs = long("at_ns")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, toAgent, seq)
        index(false, fromAgent, type)
    }
}
