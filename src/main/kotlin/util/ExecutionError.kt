package ink.chyk.edelweiss.util

import ink.chyk.edelweiss.llm.transport.LlmHttpException
import kotlinx.serialization.Serializable

@Serializable
data class ExecutionError(
    val type: String,
    val message: String,
    val status: Int? = null,
    val responseBody: String? = null,
    val stackTrace: String,
) {
    companion object {
        private fun String.redacted(limit: Int, apiKey: String): String {
            val safe = if (apiKey.isEmpty()) this else replace(apiKey, "[REDACTED]")
            return safe.take(limit).dropLastWhile { it.isHighSurrogate() }
        }

        fun message(type: String, text: String, apiKey: String) =
            ExecutionError(type, text.redacted(4096, apiKey), stackTrace = "")

        fun from(error: Throwable, apiKey: String): ExecutionError {
            val http = error as? LlmHttpException
            val message = if (http != null) "HTTP ${http.status}" else error.message.orEmpty()
            val trace = if (http == null) error.stackTraceToString() else
                error.stackTrace.joinToString("\n") { "at $it" }
            return ExecutionError(
                error.javaClass.name, message.redacted(4096, apiKey), http?.status, http?.responseBody?.redacted(4096, apiKey),
                trace.redacted(32768, apiKey),
            )
        }
    }
}
