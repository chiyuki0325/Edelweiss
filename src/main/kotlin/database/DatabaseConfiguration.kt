package ink.chyk.edelweiss.database

import ink.chyk.edelweiss.config.AppConfig
import ink.chyk.edelweiss.database.repos.AgentCompactionRepository
import ink.chyk.edelweiss.database.repos.AgentStepRepository
import ink.chyk.edelweiss.database.repos.ChatEventRepository
import ink.chyk.edelweiss.database.repos.MediaCacheRepository
import ink.chyk.edelweiss.database.repos.MediaDescriptionRepository
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.MediaCacheTable
import ink.chyk.edelweiss.database.tables.MediaDescriptionsTable
import ink.chyk.edelweiss.database.tables.OneBotInboxTable
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

@Configuration(proxyBeanMethods = false)
class DatabaseConfiguration {
    @Bean
    fun database(config: AppConfig): Database {
        val path = Path(config.database.path).toAbsolutePath()
        path.parent.createDirectories()
        val database = Database.connect(
            url = "jdbc:sqlite:$path",
            driver = "org.sqlite.JDBC",
        )
        transaction(database) {
            SchemaUtils.create(
                ChatEventsTable,
                OneBotInboxTable,
                AgentStepsTable,
                MediaCacheTable,
                MediaDescriptionsTable,
                AgentCompactionsTable,
            )
        }
        return database
    }

    @Bean
    fun chatEventRepository(database: Database): ChatEventRepository =
        ChatEventRepository(database)

    @Bean
    fun agentStepRepository(database: Database): AgentStepRepository =
        AgentStepRepository(database)

    @Bean
    fun oneBotInboxRepository(database: Database, events: ChatEventRepository): OneBotInboxRepository =
        OneBotInboxRepository(database, events)

    @Bean
    fun mediaCacheRepository(database: Database): MediaCacheRepository =
        MediaCacheRepository(database)

    @Bean
    fun mediaDescriptionRepository(database: Database): MediaDescriptionRepository =
        MediaDescriptionRepository(database)

    @Bean
    fun agentCompactionRepository(database: Database): AgentCompactionRepository =
        AgentCompactionRepository(database)
}
