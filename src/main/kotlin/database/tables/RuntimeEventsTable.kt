package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object RuntimeEventsTable : Table("runtime_events") {
    val id = long("id").autoIncrement()
    val agentId = text("agent_id")
    val type = text("type")
    val payload = text("payload")
    val atNs = long("at_ns")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, id)
    }
}
