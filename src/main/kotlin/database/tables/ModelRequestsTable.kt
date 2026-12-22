package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ModelRequestsTable : Table("model_requests") {
    val id = long("id").autoIncrement()
    val chatId = text("chat_id")
    val agentId = text("agent_id").nullable()
    val runId = text("run_id").nullable()
    val seq = long("seq").nullable()
    val attempt = integer("attempt")
    val purpose = text("purpose")
    val modelKey = text("model_key")
    val modelName = text("model_name")
    val startedAtNs = long("started_at_ns")
    val endedAtNs = long("ended_at_ns").nullable()
    val status = text("status")
    val finishReason = text("finish_reason").nullable()
    val inputTokens = long("input_tokens").nullable()
    val outputTokens = long("output_tokens").nullable()
    val cacheReadTokens = long("cache_read_tokens").nullable()
    val cacheCreationTokens = long("cache_creation_tokens").nullable()
    val error = text("error").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, startedAtNs)
        index(false, agentId, id)
        index(false, agentId, status, id)
        index(false, runId, seq, attempt)
    }
}
