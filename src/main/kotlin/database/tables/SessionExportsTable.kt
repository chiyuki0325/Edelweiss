package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object SessionExportsTable : Table("session_exports") {
    val agentId = text("agent_id")
    val shard = long("shard")
    val through = long("through")
    val checksum = text("checksum")
    override val primaryKey = PrimaryKey(agentId, shard)
}
