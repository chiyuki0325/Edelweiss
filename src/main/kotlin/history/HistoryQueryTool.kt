package ink.chyk.edelweiss.history

import ink.chyk.edelweiss.agent.Agent
import ink.chyk.edelweiss.agent.tool.AgentTool
import ink.chyk.edelweiss.agent.tool.ToolExecutionLane
import ink.chyk.edelweiss.agent.tool.ToolOutcome
import ink.chyk.edelweiss.agent.tool.ToolRecoveryPolicy
import ink.chyk.edelweiss.agent.tool.objectSchema
import ink.chyk.edelweiss.agent.tool.typedTool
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
    return typedTool<QueryHistoryArgs>(
        name = QUERY_HISTORY_TOOL_NAME,
        description = historyToolDescription(includeChat = chatId != null),
        parameters = objectSchema {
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
                    ToolOutcome.json(environment.value.query(sql).toJson())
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

private fun historyToolDescription(includeChat: Boolean): String = buildString {
    append("Execute one read-only SQLite SELECT statement against this agent's persisted history. ")
    append("Returns JSON with columns, rows, rowCount, truncated. Available views: ")
    if (includeChat) {
        append(
            "chat_timeline(seq, kind, occurred_at, occurred_at_sec, message_id, sender_id, sender_name, " +
                "sender_username, sender_is_bot, reply_to_message_id, text, attachment_count, is_deleted), ",
        )
        append("chat_users(user_id, display_name, username, is_bot, tag, role), ")
    }
    append(
        "agent_steps(seq, started_at, started_at_sec, committed_at, model_name, text, tool_calls), " +
            "agent_messages(seq, from_agent, type, content, at, at_sec), " +
            "background_tasks(id, seq, tool_name, intention, status, started_at, completed_at, " +
            "completed_at_sec, final_summary, output_path). ",
    )
    if (includeChat) {
        append("search_chat(keyword) returns (seq, rank) for the current chat's messages. ")
    }
    append("json_each(json) and json_tree(json) are available.")
}
