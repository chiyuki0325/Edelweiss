package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object AgentRunsTable : Table("agent_runs") {
    val id = long("id").autoIncrement()
    val runId = text("run_id").uniqueIndex()
    val agentId = text("agent_id")
    val chatId = text("chat_id")
    val startedAtNs = long("started_at_ns")
    val endedAtNs = long("ended_at_ns").nullable()
    val triggers = text("triggers")
    val endReason = text("end_reason").nullable()
    val failedRequestId = long("failed_request_id").nullable()
    val error = text("error").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, id)
    }
}

object AgentErrorsTable : Table("agent_errors") {
    val id = long("id").autoIncrement()
    val agentId = text("agent_id")
    val runId = text("run_id").nullable()
    val atNs = long("at_ns")
    val errorSource = text("source")
    val subject = text("subject")
    val callId = text("call_id").nullable()
    val error = text("error")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, atNs)
        index(false, runId)
    }
}
