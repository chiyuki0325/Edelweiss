package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object AgentProgressTable : Table("agent_progress") {
    val agentId = text("agent_id")
    val readUpToSeq = long("read_up_to_seq").default(0L)
    val handledUpToSeq = long("handled_up_to_seq").default(0L)
    override val primaryKey = PrimaryKey(agentId)
}
