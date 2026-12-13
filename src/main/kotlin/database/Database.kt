package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatModesTable
import ink.chyk.edelweiss.database.tables.MediaCacheTable
import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

/** 打开 SQLite 数据库并确保所有业务表已创建。 */
fun openDatabase(config: DatabaseConfig): Database = openDatabase(config.path)

/** 按路径打开 SQLite 数据库并确保所有业务表已创建。 */
fun openDatabase(path: String): Database {
    val resolvedPath = Path(path).toAbsolutePath()
    resolvedPath.parent.createDirectories()
    val database = Database.connect(
        url = "jdbc:sqlite:$resolvedPath",
        driver = "org.sqlite.JDBC",
    )
    transaction(database) {
        SchemaUtils.create(
            ChatEventsTable,
            ChatModesTable,
            OneBotInboxTable,
            AgentStepsTable,
            MediaCacheTable,
            MediaDescriptionsTable,
            AgentCompactionsTable,
            BackgroundTasksTable,
        )
    }
    return database
}
