package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatModesTable
import ink.chyk.edelweiss.database.tables.ClockTable
import ink.chyk.edelweiss.database.tables.MediaCacheTable
import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

/** 打开 SQLite 数据库，必要时迁移旧结构，并确保所有业务表已创建。 */
fun openDatabase(config: DatabaseConfig): Database = openDatabase(config.path)

/** 按路径打开 SQLite 数据库，必要时迁移旧结构，并确保所有业务表已创建。 */
fun openDatabase(path: String): Database {
    val resolvedPath = Path(path).toAbsolutePath()
    resolvedPath.parent.createDirectories()
    SchemaMigrator.migrateIfNeeded(resolvedPath)
    val database = Database.connect(
        url = "jdbc:sqlite:$resolvedPath",
        driver = "org.sqlite.JDBC",
    )
    transaction(database) {
        SchemaUtils.create(
            ClockTable,
            ChatEventsTable,
            ChatModesTable,
            OneBotInboxTable,
            AgentStepsTable,
            MediaCacheTable,
            MediaDescriptionsTable,
            AgentCompactionsTable,
            BackgroundTasksTable,
        )
        ClockTable.insertIgnore {
            it[id] = 1
            it[lastSeq] = 0
        }
    }
    return database
}
