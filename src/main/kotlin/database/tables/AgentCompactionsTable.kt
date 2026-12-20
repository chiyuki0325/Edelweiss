package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object AgentCompactionsTable : Table("agent_compactions") {
    val agentId = varchar("agent_id", 128)
    val cutoffSeq = long("cutoff_seq")
    val summary = text("summary")
    val updatedAtNs = long("updated_at_ns")

    override val primaryKey = PrimaryKey(agentId)
}
