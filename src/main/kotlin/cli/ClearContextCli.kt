package ink.chyk.edelweiss.cli

import ink.chyk.edelweiss.agent.background.BackgroundTaskStatus
import ink.chyk.edelweiss.agent.persistence.SequenceRepository
import ink.chyk.edelweiss.agent.timeline.StepStatus
import ink.chyk.edelweiss.config.DatabaseConfig
import ink.chyk.edelweiss.database.SchemaMigrator
import ink.chyk.edelweiss.database.tables.AgentCompactionsTable
import ink.chyk.edelweiss.database.tables.AgentMessagesTable
import ink.chyk.edelweiss.database.tables.AgentProgressTable
import ink.chyk.edelweiss.database.tables.AgentStepsTable
import ink.chyk.edelweiss.database.tables.BackgroundTasksTable
import ink.chyk.edelweiss.database.tables.ChatEventsTable
import ink.chyk.edelweiss.database.tables.ChatTimelineTable
import ink.chyk.edelweiss.database.tables.ChatsTable
import ink.chyk.edelweiss.database.tables.ClockTable
import ink.chyk.edelweiss.database.tables.RuntimeEventsTable
import ink.chyk.edelweiss.database.toEpochNanos
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.Path
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

/**
 * 离线推进指定聊天时间线游标前的检查结果。
 *
 * 各计数表示当前切点之后、下次启动时会进入模型上下文的条目数量；
 * 推进游标不会删除这些行，只是让模型上下文从新切点之后重新开始。
 */
data class ContextClearPlan(
    val chatId: String,
    val agentId: String,
    val exists: Boolean,
    val clockLastSeq: Long,
    val currentCutoffSeq: Long,
    val currentReadUpToSeq: Long,
    val currentHandledUpToSeq: Long,
    val summaryLength: Int,
    val compactedTitle: String?,
    val currentTitle: String?,
    val chatTimelineCount: Long,
    val agentStepsCount: Long,
    val agentMessagesCount: Long,
    val backgroundTasksCount: Long,
    val runningBackgroundTasksCount: Long,
    val runtimeEventsCount: Long,
) {
    val hasSummary: Boolean get() = summaryLength > 0

    val needsTitleSync: Boolean get() = currentTitle != null && compactedTitle != currentTitle

    val totalActiveEntries: Long
        get() = chatTimelineCount + agentStepsCount + agentMessagesCount +
            backgroundTasksCount + runtimeEventsCount

    /** 预估推进后的目标序号；若存在未收尾的 RUNNING 后台任务，结算它们会各自消耗一个序号。 */
    val expectedTargetSeq: Long
        get() = maxOf(
            clockLastSeq + runningBackgroundTasksCount,
            currentCutoffSeq,
            currentReadUpToSeq,
            currentHandledUpToSeq,
        )

    val alreadyEmpty: Boolean
        get() = totalActiveEntries == 0L &&
            runningBackgroundTasksCount == 0L &&
            !hasSummary &&
            !needsTitleSync &&
            currentReadUpToSeq >= currentCutoffSeq &&
            currentHandledUpToSeq >= currentCutoffSeq
}

/** 离线清空上下文提交后的结果。 */
data class ContextClearResult(
    val chatId: String,
    val agentId: String,
    val previousCutoffSeq: Long,
    val previousReadUpToSeq: Long,
    val previousHandledUpToSeq: Long,
    val targetSeq: Long,
    val clearedSummaryLength: Int,
    val interruptedTasks: Int,
    val syncedTitle: String?,
)

/**
 * 在不删除历史数据的前提下，通过推进时间线游标并清空摘要来重置单个聊天的模型上下文。
 *
 * 适用于离线操作（服务停止后修改 SQLite，重启生效）。
 * `AgentContext` 启动时按 `agent_compactions.cutoff_seq` 恢复各条时间线，且对空白 `summary`
 * 不注入 `<conversation-summary>`；同时推进 `agent_progress` 维持 `cutoff_seq <= read_up_to_seq`
 * 与 `handled_up_to_seq <= read_up_to_seq` 的不变量，并同步 `chats.compacted_title` 为最新群名。
 */
object ChatContextClearer {
    private const val INTERRUPTED_TASK_SUMMARY = "Task interrupted: context cleared."

    fun agentIdForChat(chatId: String): String {
        require(chatId.isNotBlank()) { "chatId 不能为空" }
        return "chat:$chatId"
    }

    /**
     * 打开已存在的 SQLite 数据库并校验 schema 版本。
     *
     * 不走 `openDatabase`：离线工具不应在输错路径时新建空库，也不应静默执行结构迁移。
     */
    fun openExistingDatabase(path: Path): Database {
        val resolved = path.toAbsolutePath().normalize()
        require(Files.isRegularFile(resolved)) { "数据库文件不存在：$resolved" }

        DriverManager.getConnection("jdbc:sqlite:$resolved").use { connection ->
            val version = connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA user_version").use { result ->
                    check(result.next()) { "无法读取数据库 user_version：$resolved" }
                    result.getInt(1)
                }
            }
            check(version == SchemaMigrator.SCHEMA_VERSION) {
                "数据库 schema 版本为 v$version，当前工具要求 v${SchemaMigrator.SCHEMA_VERSION}；请先启动主程序完成迁移或更新版本。"
            }
            val hasClock = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT 1 FROM clock WHERE id = 1").use { it.next() }
            }
            check(hasClock) { "数据库 clock 表缺少全局时钟记录（id = 1）：$resolved" }
        }

        return Database.connect(
            url = "jdbc:sqlite:$resolved",
            driver = "org.sqlite.JDBC",
        )
    }

    fun inspect(database: Database, chatId: String): ContextClearPlan {
        val agentId = agentIdForChat(chatId)
        return transaction(database) {
            val clockLastSeq = readClockLastSeq()
            val compaction = AgentCompactionsTable.selectAll()
                .where { AgentCompactionsTable.agentId eq agentId }
                .singleOrNull()
            val progress = AgentProgressTable.selectAll()
                .where { AgentProgressTable.agentId eq agentId }
                .singleOrNull()
            val chat = ChatsTable.selectAll()
                .where { ChatsTable.chatId eq chatId }
                .singleOrNull()

            val currentCutoff = compaction?.get(AgentCompactionsTable.cutoffSeq) ?: 0L
            val summary = compaction?.get(AgentCompactionsTable.summary).orEmpty()
            val summaryLength = if (summary.isBlank()) 0 else summary.length
            val currentRead = progress?.get(AgentProgressTable.readUpToSeq) ?: 0L
            val currentHandled = progress?.get(AgentProgressTable.handledUpToSeq) ?: 0L

            val chatTimelineCount = ChatTimelineTable.selectAll()
                .where { (ChatTimelineTable.chatId eq chatId) and (ChatTimelineTable.seq greater currentCutoff) }
                .count()
            val agentStepsCount = AgentStepsTable.selectAll()
                .where {
                    (AgentStepsTable.agentId eq agentId) and
                        (AgentStepsTable.status eq StepStatus.COMPLETED.name) and
                        (AgentStepsTable.seq greater currentCutoff)
                }
                .count()
            val agentMessagesCount = AgentMessagesTable.selectAll()
                .where { (AgentMessagesTable.toAgent eq agentId) and (AgentMessagesTable.seq greater currentCutoff) }
                .count()
            val backgroundTasksCount = BackgroundTasksTable.selectAll()
                .where {
                    (BackgroundTasksTable.agentId eq agentId) and
                        (BackgroundTasksTable.status neq BackgroundTaskStatus.RUNNING.name) and
                        (BackgroundTasksTable.completedSeq greater currentCutoff)
                }
                .count()
            val runningBackgroundTasksCount = BackgroundTasksTable.selectAll()
                .where {
                    (BackgroundTasksTable.agentId eq agentId) and
                        (BackgroundTasksTable.status eq BackgroundTaskStatus.RUNNING.name)
                }
                .count()
            val runtimeEventsCount = RuntimeEventsTable.selectAll()
                .where { (RuntimeEventsTable.agentId eq agentId) and (RuntimeEventsTable.seq greater currentCutoff) }
                .count()

            val exists = chat != null ||
                compaction != null ||
                progress != null ||
                chatTimelineCount > 0L ||
                agentStepsCount > 0L ||
                agentMessagesCount > 0L ||
                backgroundTasksCount > 0L ||
                runningBackgroundTasksCount > 0L ||
                runtimeEventsCount > 0L ||
                hasAnyHistoricalRecord(chatId, agentId)

            ContextClearPlan(
                chatId = chatId,
                agentId = agentId,
                exists = exists,
                clockLastSeq = clockLastSeq,
                currentCutoffSeq = currentCutoff,
                currentReadUpToSeq = currentRead,
                currentHandledUpToSeq = currentHandled,
                summaryLength = summaryLength,
                compactedTitle = chat?.get(ChatsTable.compactedTitle),
                currentTitle = chat?.get(ChatsTable.currentTitle),
                chatTimelineCount = chatTimelineCount,
                agentStepsCount = agentStepsCount,
                agentMessagesCount = agentMessagesCount,
                backgroundTasksCount = backgroundTasksCount,
                runningBackgroundTasksCount = runningBackgroundTasksCount,
                runtimeEventsCount = runtimeEventsCount,
            )
        }
    }

    /**
     * 在单个事务内推进目标聊天的切点、已读与已处理游标，并清空压缩摘要。
     *
     * 若上次进程异常退出在 `background_tasks` 留下了该聊天的 `RUNNING` 任务，会先将其标为
     * `INTERRUPTED` 并分配序号，避免下次启动恢复时 `markRunningAsInterrupted` 为旧任务分配大于
     * `cutoff_seq` 的新序号而重新渗入上下文。
     */
    fun apply(
        database: Database,
        chatId: String,
        now: Instant = Clock.System.now(),
    ): ContextClearResult {
        val agentId = agentIdForChat(chatId)
        val sequences = SequenceRepository(database)
        val nowNs = now.toEpochNanos()

        return transaction(database) {
            val runningIds = BackgroundTasksTable.selectAll()
                .where {
                    (BackgroundTasksTable.agentId eq agentId) and
                        (BackgroundTasksTable.status eq BackgroundTaskStatus.RUNNING.name)
                }
                .orderBy(BackgroundTasksTable.id to SortOrder.ASC)
                .map { it[BackgroundTasksTable.id] }
            for (taskId in runningIds) {
                val seq = sequences.nextInTransaction()
                BackgroundTasksTable.update({ BackgroundTasksTable.id eq taskId }) {
                    it[status] = BackgroundTaskStatus.INTERRUPTED.name
                    it[completedSeq] = seq
                    it[completedAtNs] = nowNs
                    it[finalSummary] = INTERRUPTED_TASK_SUMMARY
                }
            }

            val clockLastSeq = readClockLastSeq()
            val compaction = AgentCompactionsTable.selectAll()
                .where { AgentCompactionsTable.agentId eq agentId }
                .singleOrNull()
            val progress = AgentProgressTable.selectAll()
                .where { AgentProgressTable.agentId eq agentId }
                .singleOrNull()
            val chat = ChatsTable.selectAll()
                .where { ChatsTable.chatId eq chatId }
                .singleOrNull()

            val previousCutoff = compaction?.get(AgentCompactionsTable.cutoffSeq) ?: 0L
            val previousSummary = compaction?.get(AgentCompactionsTable.summary).orEmpty()
            val clearedSummaryLength = if (previousSummary.isBlank()) 0 else previousSummary.length
            val previousRead = progress?.get(AgentProgressTable.readUpToSeq) ?: 0L
            val previousHandled = progress?.get(AgentProgressTable.handledUpToSeq) ?: 0L

            val targetSeq = maxOf(clockLastSeq, previousCutoff, previousRead, previousHandled)

            AgentCompactionsTable.upsert {
                it[AgentCompactionsTable.agentId] = agentId
                it[cutoffSeq] = targetSeq
                it[summary] = ""
                it[updatedAtNs] = nowNs
            }
            AgentProgressTable.upsert {
                it[AgentProgressTable.agentId] = agentId
                it[readUpToSeq] = targetSeq
                it[handledUpToSeq] = targetSeq
            }

            val currentTitle = chat?.get(ChatsTable.currentTitle)
            val compactedTitle = chat?.get(ChatsTable.compactedTitle)
            val syncedTitle = if (chat != null && currentTitle != null && compactedTitle != currentTitle) {
                ChatsTable.update({ ChatsTable.chatId eq chatId }) {
                    it[ChatsTable.compactedTitle] = currentTitle
                }
                currentTitle
            } else {
                null
            }

            ContextClearResult(
                chatId = chatId,
                agentId = agentId,
                previousCutoffSeq = previousCutoff,
                previousReadUpToSeq = previousRead,
                previousHandledUpToSeq = previousHandled,
                targetSeq = targetSeq,
                clearedSummaryLength = clearedSummaryLength,
                interruptedTasks = runningIds.size,
                syncedTitle = syncedTitle,
            )
        }
    }

    private fun readClockLastSeq(): Long = ClockTable.selectAll()
        .where { ClockTable.id eq 1 }
        .single()[ClockTable.lastSeq]

    private fun hasAnyHistoricalRecord(chatId: String, agentId: String): Boolean =
        ChatTimelineTable.selectAll().where { ChatTimelineTable.chatId eq chatId }.limit(1).any() ||
            ChatEventsTable.selectAll().where { ChatEventsTable.chatId eq chatId }.limit(1).any() ||
            AgentStepsTable.selectAll().where { AgentStepsTable.agentId eq agentId }.limit(1).any() ||
            AgentMessagesTable.selectAll().where { AgentMessagesTable.toAgent eq agentId }.limit(1).any() ||
            BackgroundTasksTable.selectAll().where { BackgroundTasksTable.agentId eq agentId }.limit(1).any() ||
            RuntimeEventsTable.selectAll().where { RuntimeEventsTable.agentId eq agentId }.limit(1).any()
}

//region CLI 入口

private const val USAGE =
    "Usage: ./gradlew -q --console=plain clearContext --args=\"<chat_id> [path-to-db]\""

fun main(args: Array<String>) {
    if (args.size == 1 && (args[0] == "-h" || args[0] == "--help")) {
        println(USAGE)
        println("Default db path: ${DatabaseConfig().path}")
        return
    }
    if (args.isEmpty() || args.size > 2 || args[0].isBlank()) {
        System.err.println(USAGE)
        System.err.println("Default db path: ${DatabaseConfig().path}")
        exitProcess(1)
    }

    val chatId = args[0]
    val dbPath = Path(args.getOrElse(1) { DatabaseConfig().path })

    val database = try {
        ChatContextClearer.openExistingDatabase(dbPath)
    } catch (error: Exception) {
        System.err.println(error.message ?: error::class.simpleName)
        exitProcess(1)
    }

    val plan = ChatContextClearer.inspect(database, chatId)
    printPlan(plan, dbPath)

    if (!plan.exists) {
        println("数据库中未找到该聊天的记录，无需操作。")
        if (chatId.startsWith("chat:")) {
            println("提示：请传入 chat_id（如 ${chatId.removePrefix("chat:")}），无需带 chat: 前缀。")
        }
        return
    }

    if (plan.alreadyEmpty) {
        println("该聊天的模型上下文已经为空，无需操作。")
        return
    }

    println("注意：请先停止 Edelweiss 主服务再执行本操作；历史数据不会被删除，仍可通过历史检索查询。")
    print("再次输入 chat_id 以确认清空上下文：")
    System.out.flush()
    val answer = readlnOrNull()
    if (answer != chatId) {
        println("确认不匹配，已取消。")
        return
    }

    val result = ChatContextClearer.apply(database, chatId)
    println()
    println("已推进时间线游标（未删除任何历史记录）：")
    println("  cutoff_seq:        ${result.previousCutoffSeq} -> ${result.targetSeq}")
    println("  read_up_to_seq:    ${result.previousReadUpToSeq} -> ${result.targetSeq}")
    println("  handled_up_to_seq: ${result.previousHandledUpToSeq} -> ${result.targetSeq}")
    if (result.clearedSummaryLength > 0) {
        println("  summary:           已清空（原 ${result.clearedSummaryLength} 字符）")
    }
    if (result.interruptedTasks > 0) {
        println("  background_tasks:  已将 ${result.interruptedTasks} 个遗留 RUNNING 任务标记为 INTERRUPTED")
    }
    if (result.syncedTitle != null) {
        println("  compacted_title:   已同步为 \"${result.syncedTitle}\"")
    }
    println()
    println("Done.")
}

private fun printPlan(plan: ContextClearPlan, dbPath: Path) {
    println("Chat ID:  ${plan.chatId}")
    println("Agent ID: ${plan.agentId}")
    println("Database: ${dbPath.toAbsolutePath().normalize()}")
    println()
    if (!plan.exists) return

    println("游标变更预览：")
    println("  clock.last_seq:    ${plan.clockLastSeq}")
    println("  cutoff_seq:        ${plan.currentCutoffSeq} -> ${plan.expectedTargetSeq}")
    println("  read_up_to_seq:    ${plan.currentReadUpToSeq} -> ${plan.expectedTargetSeq}")
    println("  handled_up_to_seq: ${plan.currentHandledUpToSeq} -> ${plan.expectedTargetSeq}")
    println(
        "  summary:           " + if (plan.hasSummary) {
            "已有摘要（${plan.summaryLength} 字符）-> 清空"
        } else {
            "无"
        },
    )
    if (plan.needsTitleSync) {
        println("  compacted_title:   ${plan.compactedTitle ?: "<null>"} -> ${plan.currentTitle}")
    }
    println()

    println("将从模型上下文跳过（保留在数据库中不删除）：")
    val counts = listOf(
        "chat_timeline" to plan.chatTimelineCount,
        "agent_steps" to plan.agentStepsCount,
        "agent_messages" to plan.agentMessagesCount,
        "background_tasks" to plan.backgroundTasksCount,
        "background_tasks (RUNNING -> INTERRUPTED)" to plan.runningBackgroundTasksCount,
        "runtime_events" to plan.runtimeEventsCount,
    )
    for ((name, count) in counts) {
        if (count > 0L) println("  $name: $count")
    }
    println("  TOTAL: ${plan.totalActiveEntries + plan.runningBackgroundTasksCount}")
    println()
}

//endregion
