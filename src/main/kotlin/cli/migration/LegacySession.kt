package ink.chyk.edelweiss.cli.migration

import ink.chyk.edelweiss.agent.persistence.AgentMessageRepository
import ink.chyk.edelweiss.agent.persistence.BackgroundTaskRepository
import ink.chyk.edelweiss.agent.persistence.RuntimeEventRepository
import ink.chyk.edelweiss.agent.persistence.SqliteSession
import ink.chyk.edelweiss.agent.session.SessionEntry.ApplicationItem
import ink.chyk.edelweiss.agent.session.SessionEntry.Item
import ink.chyk.edelweiss.agent.session.SessionEntry.ModelItem
import ink.chyk.edelweiss.agent.session.completePrefixes
import ink.chyk.edelweiss.agent.subagent.AgentMessageType
import ink.chyk.edelweiss.chat.observation.ChatRenderer
import ink.chyk.edelweiss.chat.renderChatWorkMetadata
import ink.chyk.edelweiss.llm.responses.ContentItem
import ink.chyk.edelweiss.llm.responses.ResponseItem
import ink.chyk.edelweiss.llm.responses.inputMessage
import ink.chyk.edelweiss.llm.responses.toJson
import ink.chyk.edelweiss.tools.renderWorkMotivation
import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.Database

//region 旧 Step

private fun input(text: String) = ModelItem.of(inputMessage("user", text))

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

private fun convert(entries: String, model: String) = buildList<ModelItem> {
    for (entry in Json.parseToJsonElement(entries).jsonArray.map { it.jsonObject }) {
        when (entry.str("type")) {
            "assistant" -> for (item in entry.getValue("content").jsonArray.map { it.jsonObject }) {
                val response = when (item.str("type")) {
                    "reasoning" -> {
                        check(item.str("sourceFormat") == "CHAT_COMPLETIONS") { "Unexpected reasoning format" }
                        continue
                    }
                    "tool_call" -> ResponseItem.FunctionCall(item.str("callId"), item.str("name"), item.getValue("arguments").toString())
                    "text" -> ResponseItem.Message("assistant", listOf(ContentItem.OutputText(item.str("text"))))
                    else -> error("unknown output")
                }
                add(ModelItem.fromJson(response.toJson(), model))
            }
            "tool_result" -> {
                val block = entry.getValue("content").jsonArray.single().jsonObject
                check(block.str("type") == "text")
                add(ModelItem.of(ResponseItem.FunctionCallOutput(entry.str("callId"), block.str("text"))))
            }
            else -> error("unknown entry")
        }
    }
}

//endregion

//region 按旧序号归并

private data class Cut(val seq: Long, val summary: String)

internal suspend fun Connection.migrateSessions(db: Database): List<MigratedHistory> {
    val agents = query("SELECT agent_id FROM old.agent_progress ORDER BY agent_id") { it.getString(1) }
    return agents.map { id ->
        val cut = query("SELECT cutoff_seq,summary FROM old.agent_compactions WHERE agent_id=?", id) {
            Cut(it.getLong(1), it.getString(2))
        }.singleOrNull()
        val chatId = id.takeIf { it.startsWith("chat:") }?.removePrefix("chat:")
        val chat = chatId?.let { LegacyChat(this, it) }
        val batches = sortedMapOf<Long, List<Item>>()
        fun add(seq: Long, items: List<Item>) {
            check(batches.put(seq, items) == null) { "Duplicate seq $seq" }
        }
        if (chat != null) {
            add(0, listOf(chat.meta()))
            query("SELECT * FROM old.chat_timeline WHERE chat_id=? ORDER BY seq", chatId) {
                val seq = it.getLong("seq")
                val item = chat.project(it, seq > (cut?.seq ?: 0))
                if (item != null) add(seq, listOf(item))
            }
        }
        query("SELECT seq,entries,model_name FROM old.agent_steps WHERE agent_id=?", id) {
            val items = convert(it.getString(2), it.getString(3))
            check(items.isNotEmpty()) { "Empty step at seq ${it.getLong(1)}" }
            add(it.getLong(1), items)
        }

        val render = if (chat == null) ::renderWorkMotivation else ::renderChatWorkMetadata
        val mail = AgentMessageRepository(db).load(id, 0)
        val parent = mail.singleOrNull { it.type == AgentMessageType.TASK }?.from
        val messages = mail.associateBy { it.id }
        val tasks = BackgroundTaskRepository(db).loadCompleted(id).associateBy { it.id }
        val runtime = RuntimeEventRepository(db).loadAfter(id, 0).associateBy { it.id }
        query("SELECT seq,id FROM old.agent_messages WHERE to_agent=?", id) {
            val message = messages.getValue(it.getLong(2)).copy(parentId = parent)
            add(it.getLong(1), listOf(input(message.render(render))))
        }
        query("SELECT completed_seq,id FROM old.background_tasks WHERE agent_id=?", id) {
            add(it.getLong(1), listOf(input(tasks.getValue(it.getLong(2)).renderCompletionXml(render))))
        }
        query("SELECT seq,id FROM old.runtime_events WHERE agent_id=?", id) {
            add(it.getLong(1), listOf(input(runtime.getValue(it.getLong(2)).renderXml(render))))
        }

        val session = SqliteSession(id, db)
        val records = session.append(batches.values.flatten())
        check(records.isEmpty() || records.size in completePrefixes(records)) { "Incomplete tools in legacy session" }
        val covered = if (cut == null) 0 else batches.entries.takeWhile { it.key <= cut.seq }.sumOf { it.value.size }
        val compacted = cut?.let {
            check(covered > 0) { "No history at cutoff ${it.seq}" }
            val replacement = buildList {
                if (chat != null) add(chat.meta())
                if (it.summary.isNotBlank()) add(input("<conversation-summary>\n${it.summary}\n</conversation-summary>"))
            }
            session.compact(records[covered - 1].id, replacement)
        }
        chat?.save(compacted?.id)
        MigratedHistory(id, records.size, covered)
    }
}

//endregion

internal class MigratedHistory(private val id: String, val size: Int, private val covered: Int) {
    suspend fun verify(db: Database) {
        val session = SqliteSession(id, db)
        val history = session.history()
        val context = session.context("migration")
        check(history.size == size + if (covered > 0) 1 else 0)
        check(context.compaction?.through == history.getOrNull(covered - 1)?.id)
        check(context.tail.size == size - covered)
        check(context.unfinishedCalls().isEmpty())
        check(context.input(ChatRenderer).size == context.tail.size + context.compaction?.replacement.orEmpty().size)
        for (record in history) {
            when (val item = record.entry) {
                is ApplicationItem -> ChatRenderer.render(item)
                is ModelItem -> {
                    check(item.itemType != "reasoning")
                    item.decode()
                }
                else -> Unit
            }
        }
    }
}
