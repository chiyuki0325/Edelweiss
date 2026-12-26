package ink.chyk.edelweiss.history

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.typedTool
import ink.chyk.edelweiss.agent.tool.workToolSchema
import java.nio.file.Path
import java.sql.SQLException
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

const val QUERY_HISTORY_TOOL_NAME = "query_history"

@Serializable
private data class QueryHistoryArgs(
    val sql: String,
)

/**
 * 给持久化 agent 的只读历史查询工具。
 *
 * 主聊天 agent 额外拥有当前群的聊天视图和 `search_chat`；子代理只有自己的 step、收件箱和后台任务视图。
 */
fun queryHistoryTool(
    agent: Agent,
    databasePath: Path,
    chatId: String?,
    blockedUserIds: Collection<String>,
    zone: ZoneId,
    queryTimeout: Duration = 5.seconds,
    maxRows: Int = 1000,
): AgentTool {
    val environment = lazy {
        HistoryQueryEnvironment(
            databasePath = databasePath,
            agentId = agent.id,
            chatId = chatId,
            blockedUserIds = blockedUserIds,
            zone = zone,
            queryTimeout = queryTimeout,
            maxRows = maxRows,
        ).also { env -> agent.addCloseListener { env.close() } }
    }
    return historySelectTool(
        historyToolDescription(chatId != null, maxRows, chatId?.startsWith("telegram:-100") == true),
    ) { environment.value.query(it) }
}

internal fun historySelectTool(
    description: String,
    query: suspend (String) -> HistoryQueryResult,
): AgentTool {
    return typedTool<QueryHistoryArgs>(
        name = QUERY_HISTORY_TOOL_NAME,
        description = description,
        parameters = workToolSchema {
            string(
                name = "sql",
                description = "One read-only SQLite SELECT statement.",
                required = true,
            )
        },
        lane = ToolExecutionLane.PARALLEL,
        recoveryPolicy = ToolRecoveryPolicy.RETRYABLE,
        execute = { args ->
            val sql = args.sql.trim()
            if (sql.isEmpty()) {
                ToolOutcome.error("sql must not be empty")
            } else {
                try {
                    ToolOutcome.text(query(sql).toTsv())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: HistoryQueryTimeoutException) {
                    ToolOutcome.error(error.message ?: "Query timed out")
                } catch (error: SQLException) {
                    ToolOutcome.error(error.message ?: "SQL error")
                } catch (error: Exception) {
                    ToolOutcome.error(error.message ?: error::class.simpleName ?: "Query failed")
                }
            }
        },
    )
}

private fun historyToolDescription(
    includeChat: Boolean,
    maxRows: Int,
    telegramSupergroup: Boolean,
): String = buildString {
    append("Execute one read-only SQLite SELECT statement against this agent's persisted history. ")
    append("Returns TSV text; NULL is written as \\N, and backslash, tab, CR and LF in values are escaped. ")
    append("At most $maxRows rows are returned.\n\n")
    val timelineViews = if (includeChat) {
        "`chat_timeline`, `agent_steps`, `agent_messages`, `background_tasks`"
    } else {
        "`agent_steps`, `agent_messages`, `background_tasks`"
    }
    append("Timeline views ($timelineViews) each expose an INTEGER `seq`: the record's position in this agent's history. ")
    append("All timeline views share one increasing sequence (unique, never reused, gaps allowed). ")
    append(
        "Rows from different timeline views are comparable and ordered by `seq`; " +
            "time columns are for display and filtering.\n\n",
    )
    append("Views: ")
    if (includeChat) {
        append(
            "chat_timeline(seq, kind, occurred_at, occurred_at_sec, message_id, sender_id, sender_name, " +
                "sender_username, sender_is_bot, reply_to_message_id, text, attachment_count, is_deleted, ext), ",
        )
        append("chat_users(user_id, display_name, username, is_bot, tag, role), ")
    }
    append(
        "agent_steps(seq, started_at, started_at_sec, committed_at, model_name, text, tool_calls), " +
            "agent_messages(seq, from_agent, type, content, at, at_sec), " +
            "background_tasks(id, seq, tool_name, original_motivation, intention, status, started_at, completed_at, " +
                "completed_at_sec, final_summary, output_path).\n\n",
    )
    if (includeChat) {
        append("Use search_chat(keyword), a table-valued function (use it in FROM), for full-text substring search ")
        append("over the current chat's messages; it returns matching (seq, rank) ordered by relevance, ")
        append("and its seq uses the same sequence. ")
    }
    append("SQLite JSON functions including json_each(json) and json_tree(json) are available.")
    if (telegramSupergroup) {
        append(" Telegram supergroup message links: https://t.me/c/<current chat-id without 'telegram:-100'>/<message_id>.")
    }
}
