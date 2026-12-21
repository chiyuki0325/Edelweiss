package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

/**
 * 系统向 agent 上下文投递的运行时事件表，按 `agent_id` 归属。
 *
 * 记录后台任务停滞检查（`task_still_running`）以及未来定时唤醒、周期巡检等由框架生成的事件，
 * 使这些曾经进入过模型上下文前缀的条目能跨重启按 `(agent_id, seq)` 无损重建，并在压缩时随 `cutoffSeq` 推进自然退出窗口。
 */
object RuntimeEventsTable : Table("runtime_events") {
    val id = long("id").autoIncrement()
    val seq = long("seq")
    val agentId = text("agent_id")
    val type = text("type")
    val payload = text("payload")
    val atNs = long("at_ns")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, seq)
    }
}
