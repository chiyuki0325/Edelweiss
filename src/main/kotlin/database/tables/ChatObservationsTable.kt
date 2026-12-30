package ink.chyk.edelweiss.database.tables

import org.jetbrains.exposed.v1.core.Table

object ChatObservationsTable : Table("chat_observations") {
    val agentId = text("agent_id")
    val chatId = text("chat_id")
    val cursor = long("cursor")
    val lastCompactionId = long("last_compaction_id").nullable()
    val seenUsers = text("seen_users")

    override val primaryKey = PrimaryKey(agentId, chatId)
}
