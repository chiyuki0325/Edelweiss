package ink.chyk.edelweiss.demo

import ink.chyk.edelweiss.chat.persistence.ChatTimelineFts
import ink.chyk.edelweiss.database.openDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

private data class DemoOptions(
    val database: Path,
    val chatId: String?,
    val limit: Int,
)

fun main(args: Array<String>) {
    val options = try {
        parseOptions(args)
    } catch (error: IllegalArgumentException) {
        System.err.println(error.message)
        exitProcess(1)
    }
    val source = options.database.toAbsolutePath()
    if (!Files.isRegularFile(source)) {
        System.err.println("数据库不存在：$source")
        exitProcess(1)
    }

    val workDir = Files.createTempDirectory("edelweiss-fts-")
    try {
        val demoDb = workDir.resolve("demo.db")
        snapshotDatabase(source, demoDb)
        val openStart = System.nanoTime()
        openDatabase(demoDb.toString(), mediaCacheDir = workDir.resolve("media"))
        val openMs = elapsedMillis(openStart)
        DriverManager.getConnection("jdbc:sqlite:$demoDb").use { connection ->
            println("source: $source")
            println("demo db: $demoDb")
            println("indexed rows: ${countIndexedRows(connection)} (migrate/open ${openMs} ms)")
            println("输入关键词搜索，:help 查看命令。")
            consoleLoop(connection, options, demoDb, openMs)
        }
    } finally {
        deleteRecursively(workDir)
    }
}

private fun consoleLoop(
    connection: Connection,
    options: DemoOptions,
    demoDb: Path,
    openMs: Long,
) {
    while (true) {
        print("> ")
        System.out.flush()
        val line = readlnOrNull()?.trim() ?: break
        if (line.isEmpty()) continue
        when {
            line == ":q" || line == ":quit" || line == ":exit" -> break
            line == ":help" -> printHelp()
            line == ":stats" -> printStats(connection, demoDb, openMs)
            line == ":rebuild" -> {
                val start = System.nanoTime()
                ChatTimelineFts.rebuild(connection)
                println("rebuilt ${countIndexedRows(connection)} rows in ${elapsedMillis(start)} ms")
            }
            line.startsWith(":raw ") -> printEncoded(line.removePrefix(":raw ").trim(), options.chatId)
            line.startsWith(":bench ") -> benchmark(connection, line.removePrefix(":bench ").trim(), options)
            else -> search(connection, line, options)
        }
    }
}

private fun printHelp() {
    println(
        """
        直接输入关键词：搜索 chat_timeline.text
        :q / :quit / :exit   退出
        :stats               查看索引行数和临时库大小
        :rebuild             重建索引
        :raw <关键词>        查看逐字编码后的查询串
        :bench <关键词>      对比 FTS 和 instr 的耗时
        """.trimIndent(),
    )
}

private fun printStats(connection: Connection, demoDb: Path, openMs: Long) {
    println("indexed rows: ${countIndexedRows(connection)}")
    println("timeline rows with text: ${countTimelineTextRows(connection)}")
    println("migrate/open time: $openMs ms")
    println("demo db size: ${Files.size(demoDb)} bytes")
}

private fun printEncoded(keyword: String, chatId: String?) {
    if (keyword.isEmpty()) {
        println("用法：:raw <关键词>")
        return
    }
    println("encoded: ${ChatTimelineFts.encode(keyword)}")
    println("match: ${ChatTimelineFts.matchQuery(keyword, chatId)}")
}

private fun search(connection: Connection, keyword: String, options: DemoOptions) {
    val start = System.nanoTime()
    val results = ChatTimelineFts.search(connection, keyword, options.chatId, options.limit)
    val elapsed = elapsedMillis(start)
    if (results.isEmpty()) {
        println("没有结果（${elapsed} ms）")
        return
    }
    println("${results.size} 条结果（${elapsed} ms）")
    for (result in results) {
        println(
            "[seq=${result.seq}] ${result.chatId} ${result.kind} " +
                "${formatTime(result.occurredAtNs)} ${result.senderName ?: "-"}",
        )
        println("    ${preview(result.text)}")
    }
}

private fun benchmark(connection: Connection, keyword: String, options: DemoOptions) {
    if (keyword.isEmpty()) {
        println("用法：:bench <关键词>")
        return
    }
    val ftsStart = System.nanoTime()
    val ftsResults = ChatTimelineFts.search(connection, keyword, options.chatId, options.limit)
    val ftsMs = elapsedMillis(ftsStart)
    val instrStart = System.nanoTime()
    val instrCount = countInstrMatches(connection, keyword, options.chatId)
    val instrMs = elapsedMillis(instrStart)
    println("FTS: top ${ftsResults.size} in $ftsMs ms")
    println("instr: $instrCount match(es) in $instrMs ms")
}

private fun countIndexedRows(connection: Connection): Long =
    connection.createStatement().use { statement ->
        statement.executeQuery("SELECT COUNT(*) FROM ${ChatTimelineFts.TABLE}").use { rows ->
            check(rows.next())
            rows.getLong(1)
        }
    }

private fun countTimelineTextRows(connection: Connection): Long =
    connection.createStatement().use { statement ->
        statement.executeQuery("SELECT COUNT(*) FROM chat_timeline WHERE text IS NOT NULL").use { rows ->
            check(rows.next())
            rows.getLong(1)
        }
    }

private fun countInstrMatches(connection: Connection, keyword: String, chatId: String?): Long {
    val sql = buildString {
        append("SELECT COUNT(*) FROM chat_timeline WHERE text IS NOT NULL AND instr(text, ?) > 0")
        if (chatId != null) append(" AND chat_id = ?")
    }
    connection.prepareStatement(sql).use { select ->
        var parameter = 1
        select.setString(parameter++, keyword)
        if (chatId != null) select.setString(parameter, chatId)
        select.executeQuery().use { rows ->
            check(rows.next())
            return rows.getLong(1)
        }
    }
}

private fun snapshotDatabase(source: Path, target: Path) {
    DriverManager.getConnection("jdbc:sqlite:$source").use { connection ->
        val literal = target.toAbsolutePath().toString().replace("'", "''")
        connection.createStatement().use { statement ->
            statement.executeUpdate("VACUUM INTO '$literal'")
        }
    }
}

private fun preview(text: String?): String {
    if (text == null) return ""
    val singleLine = text.replace('\n', ' ')
    return if (singleLine.length <= 240) singleLine else singleLine.take(240) + "..."
}

private fun formatTime(epochNanos: Long): String {
    val seconds = Math.floorDiv(epochNanos, 1_000_000_000L)
    val nanos = Math.floorMod(epochNanos, 1_000_000_000L)
    return TIME_FORMAT.format(Instant.ofEpochSecond(seconds, nanos))
}

private fun elapsedMillis(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

private fun parseOptions(args: Array<String>): DemoOptions {
    var database = Paths.get("data/edelweiss.db")
    var chatId: String? = null
    var limit = 20
    var index = 0
    while (index < args.size) {
        when (val argument = args[index]) {
            "--db" -> {
                require(index + 1 < args.size) { "--db 需要一个路径" }
                database = Paths.get(args[++index])
            }
            "--chat" -> {
                require(index + 1 < args.size) { "--chat 需要一个 chat id" }
                chatId = args[++index]
            }
            "--limit" -> {
                require(index + 1 < args.size) { "--limit 需要一个正整数" }
                limit = args[++index].toIntOrNull() ?: throw IllegalArgumentException("--limit 不是整数")
                require(limit > 0) { "--limit 必须大于 0" }
            }
            "--help", "-h" -> {
                println("用法：ftsSearch [--db <path>] [--chat <id>] [--limit <n>]")
                exitProcess(0)
            }
            else -> throw IllegalArgumentException("未知参数：$argument")
        }
        index++
    }
    return DemoOptions(database, chatId, limit)
}

private fun deleteRecursively(directory: Path) {
    if (!Files.exists(directory)) return
    Files.walk(directory).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { path ->
            runCatching { Files.deleteIfExists(path) }
        }
    }
}

private val TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
