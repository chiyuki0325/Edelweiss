package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.tables.AgentErrorsTable
import ink.chyk.edelweiss.database.tables.AgentMessagesTable
import ink.chyk.edelweiss.database.tables.AgentRunsTable
import ink.chyk.edelweiss.database.tables.BackgroundTaskCompletionsTable
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.tables.ObservationCursorsTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatMessagesTable
import ink.chyk.edelweiss.database.tables.ChatObservationsTable
import ink.chyk.edelweiss.database.tables.ChatUsersTable
import ink.chyk.edelweiss.database.tables.ChatsTable
import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import ink.chyk.edelweiss.database.tables.ModelRequestsTable
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import ink.chyk.edelweiss.database.tables.RuntimeEventsTable
import ink.chyk.edelweiss.database.tables.SessionEntriesTable
import ink.chyk.edelweiss.database.tables.SessionExportsTable
import ink.chyk.edelweiss.database.tables.TelegramInstantViewImagesTable
import java.sql.DriverManager
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

private const val SCHEMA_VERSION = 17

fun openDatabase(config: DatabaseConfig): Database = openDatabase(config.path)

/** 迁移前只允许空库和当前版本，先只读检查，再配置 WAL。 */
fun openDatabase(path: String): Database {
    val resolvedPath = Path(path).toAbsolutePath()
    resolvedPath.parent.createDirectories()
    if (java.nio.file.Files.exists(resolvedPath)) {
        DriverManager.getConnection("jdbc:sqlite:${resolvedPath.toUri()}?mode=ro").use { db ->
            db.createStatement().use { statement ->
                val version = statement.executeQuery("PRAGMA user_version").use { it.getInt(1) }
                val empty = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' LIMIT 1").use { !it.next() }
                check(empty || version == SCHEMA_VERSION) { "Database v$version requires migration before opening with Session" }
            }
        }
    }
    enableWal(resolvedPath)
    val database = Database.connect(
        url = "jdbc:sqlite:$resolvedPath",
        driver = "org.sqlite.JDBC",
    )
    transaction(database) {
        SchemaUtils.create(
            ChatEventsTable,
            ChatMessagesTable,
            ChatObservationsTable,
            ChatsTable,
            ChatUsersTable,
            OneBotInboxTable,
            AgentRunsTable,
            AgentErrorsTable,
            MediaDescriptionsTable,
            ModelRequestsTable,
            BackgroundTasksTable,
            BackgroundTaskCompletionsTable,
            ObservationCursorsTable,
            AgentMessagesTable,
            RuntimeEventsTable,
            SessionEntriesTable,
            SessionExportsTable,
            TelegramInstantViewImagesTable,
        )
        (connection.connection as java.sql.Connection).createStatement().use { it.execute("PRAGMA user_version = $SCHEMA_VERSION") }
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
