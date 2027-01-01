package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object SessionEntriesTable : Table("session_entries") {
    val id = long("id").autoIncrement()
    val agentId = text("agent_id")
    val type = text("type")
    val itemType = text("item_type").nullable()
    val sourceModel = text("source_model").nullable()
    val payload = text("payload")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, agentId, id)
        index(false, agentId, type, id)
    }
}
