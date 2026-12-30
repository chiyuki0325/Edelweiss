package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object AgentMessagesTable : Table("agent_messages") {
    val metadata = text("metadata").default("{}")
    val id = long("id").autoIncrement()
    val fromAgent = text("from_agent")
    val toAgent = text("to_agent")
    val type = text("type")
    val content = text("content")
    val atNs = long("at_ns")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, toAgent, id)
        index(false, fromAgent, type)
    }
}
