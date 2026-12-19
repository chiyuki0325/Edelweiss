package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.tables.AgentMessagesTable
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatModesTable
import ink.chyk.edelweiss.database.tables.ClockTable
import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import ink.chyk.edelweiss.database.tables.ModelUsageTable
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import ink.chyk.edelweiss.database.tables.TelegramInstantViewImagesTable
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.DriverManager
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

/** 打开 SQLite 数据库，必要时迁移旧结构，并确保所有业务表已创建。 */
fun openDatabase(config: DatabaseConfig, mediaCacheDir: java.nio.file.Path? = null): Database =
    openDatabase(config.path, mediaCacheDir)

/** 按路径打开 SQLite 数据库，必要时迁移旧结构，并确保所有业务表已创建。 */
fun openDatabase(path: String, mediaCacheDir: java.nio.file.Path? = null): Database {
    val resolvedPath = Path(path).toAbsolutePath()
    resolvedPath.parent.createDirectories()
    SchemaMigrator.migrateIfNeeded(resolvedPath, mediaCacheDir)
    enableWal(resolvedPath)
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
            MediaDescriptionsTable,
            ModelUsageTable,
            AgentCompactionsTable,
            BackgroundTasksTable,
            AgentMessagesTable,
            TelegramInstantViewImagesTable,
        )
        ClockTable.insertIgnore {
            it[id] = 1
            it[lastSeq] = 0
        }
    }
    return database
}

/** SQLite 的 WAL 模式是持久化设置，打开数据库时切换到写前日志。 */
private fun enableWal(path: java.nio.file.Path) {
    DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA journal_mode = WAL").use { result ->
                check(result.next() && result.getString(1).equals("wal", ignoreCase = true)) {
                    "Cannot enable WAL mode for $path"
                }
            }
        }
    }
}
