package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ObservationCursorsTable : Table("observation_cursors") {
    val agentId = text("agent_id")
    val sourceName = text("source")
    val cursor = long("cursor")
    override val primaryKey = PrimaryKey(agentId, sourceName)
}
