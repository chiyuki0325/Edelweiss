package ink.chyk.edelweiss.agent.persistence

import ink.chyk.edelweiss.database.tables.SessionEntriesTable as Entries
import ink.chyk.edelweiss.database.tables.SessionExportsTable as Exports
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

private const val SHARD_SIZE = 10_000L

internal data class ExportShard(val start: Long, val through: Long, val checksum: String?) {
    val fileName get() = start.toString().padStart(16, '0') + ".jsonl"
}

internal class SessionExports(private val agentId: String, private val database: Database) {
    val mutex = Mutex()

    /** 固定这次导出的上界。旧分片即使没有新增记录，也要核对工作区中的文件。 */
    suspend fun plan(): List<ExportShard> = withContext(Dispatchers.IO) {
        transaction(database) {
            val shards = sortedMapOf<Long, ExportShard>()
            Exports.selectAll().where { Exports.agentId eq agentId }.forEach { row ->
                val start = row[Exports.shard]
                shards[start] = ExportShard(start, row[Exports.through], row[Exports.checksum])
            }
            val after = shards.values.lastOrNull()?.through ?: 0L
            Entries.select(Entries.id).where { (Entries.agentId eq agentId) and (Entries.id greater after) }
                .orderBy(Entries.id to SortOrder.ASC).forEach { row ->
                    val id = row[Entries.id]
                    val start = id - id % SHARD_SIZE
                    shards[start] = ExportShard(start, id, null)
                }
            shards.values.toList()
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun write(shard: ExportShard, output: OutputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val writer = DigestOutputStream(output, digest).bufferedWriter()
        transaction(database) {
            maxAttempts = 1
            Entries.selectAll().where {
                (Entries.agentId eq agentId) and (Entries.id greaterEq shard.start) and
                    (Entries.id lessEq shard.through) and Entries.excludingReasoning()
            }.orderBy(Entries.id to SortOrder.ASC).forEach { row ->
                val raw = row[Entries.payload]
                val payload = if ('\n' in raw || '\r' in raw) Json.parseToJsonElement(raw) else JsonUnquotedLiteral(raw)
                val line = buildJsonObject {
                    put("id", row[Entries.id])
                    put("type", row[Entries.type])
                    row[Entries.sourceModel]?.let { put("source_model", it) }
                    put("payload", payload)
                }
                writer.appendLine(line.toString())
            }
        }
        writer.flush()
        return HexFormat.of().formatHex(digest.digest())
    }

    suspend fun published(part: ExportShard, hash: String) = withContext(Dispatchers.IO) {
        transaction(database) {
            Exports.upsert {
                it[Exports.agentId] = this@SessionExports.agentId
                it[shard] = part.start
                it[through] = part.through
                it[checksum] = hash
            }
            Unit
        }
    }
}
