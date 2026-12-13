package ink.chyk.edelweiss.database.repos

import ink.chyk.edelweiss.database.tables.ChatModesTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * chat 运行模式的 DB 访问层。
 *
 * 每个 chat 仅存一行，[save] 在已存在时原地覆写；没有记录时 [load] 返回 false。
 */
class ChatModeRepository(
    private val database: Database,
) {
    suspend fun load(chatId: String): Boolean = withContext(Dispatchers.IO) {
        transaction(database) {
            ChatModesTable.selectAll()
                .where { ChatModesTable.chatId eq chatId }
                .singleOrNull()
                ?.get(ChatModesTable.offline)
        } ?: false
    }

    suspend fun save(chatId: String, offline: Boolean) {
        withContext(Dispatchers.IO) {
            transaction(database) {
                ChatModesTable.insertIgnore {
                    it[ChatModesTable.chatId] = chatId
                    it[ChatModesTable.offline] = offline
                }
                ChatModesTable.update({ ChatModesTable.chatId eq chatId }) {
                    it[ChatModesTable.offline] = offline
                }
            }
        }
    }
}
