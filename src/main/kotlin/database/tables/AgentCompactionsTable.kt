package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object AgentCompactionsTable : Table("agent_compactions") {
    val agentId = varchar("agent_id", 128)
    val cutoffSeq = long("cutoff_seq")
    val summary = text("summary")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(agentId)
}
