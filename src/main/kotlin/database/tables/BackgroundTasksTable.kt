package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object BackgroundTasksTable : Table("background_tasks") {
    val metadata = text("metadata").default("{}")
    val id = long("id").autoIncrement()
    val agentId = text("agent_id")
    val toolName = text("tool_name")
    val status = text("status")
    val startedAtNs = long("started_at_ns")
    val finalSummary = text("final_summary").nullable()
    val outputPath = text("output_path").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, status, id)
    }
}

/** 任务可能逆序完成。完成事件的主键在结算事务里分配。 */
object BackgroundTaskCompletionsTable : Table("background_task_completions") {
    val id = long("id").autoIncrement()
    val taskId = reference("task_id", BackgroundTasksTable.id).uniqueIndex()
    val atNs = long("at_ns")
    override val primaryKey = PrimaryKey(id)
}
