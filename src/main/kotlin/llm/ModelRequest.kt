package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.llm.transport.LlmHttpException
import kotlinx.serialization.Serializable

enum class RequestPurpose { AGENT, COMPACTION, DIRECT }

enum class RequestStatus { PENDING, COMPLETED, FAILED, CANCELLED, RETRIED, INTERRUPTED }

internal data class ModelRequest(
    val chatId: String,
    val agentId: String? = null,
    val runId: String? = null,
    val seq: Long? = null,
    val attempt: Int = 0,
    val purpose: RequestPurpose = RequestPurpose.DIRECT,
)

@Serializable
data class RequestError(
    val type: String,
    val message: String,
    val status: Int? = null,
    val responseBody: String? = null,
    val stackTrace: String,
) {
    companion object {
        fun from(error: Throwable, apiKey: String): RequestError {
            fun String.redacted(limit: Int): String {
                val safe = if (apiKey.isEmpty()) this else replace(apiKey, "[REDACTED]")
                return safe.take(limit).dropLastWhile { it.isHighSurrogate() }
            }
            val http = error as? LlmHttpException
            val message = if (http != null) "HTTP ${http.status}" else error.message.orEmpty()
            val trace = if (http == null) error.stackTraceToString() else
                error.stackTrace.joinToString("\n") { "at $it" }
            return RequestError(
                error.javaClass.name, message.redacted(4096), http?.status, http?.responseBody?.redacted(4096),
                trace.redacted(32768),
            )
        }
    }
}

internal class RetrySignal(val nextCall: LlmCall) : Exception() {
    override fun fillInStackTrace(): Throwable = this
}
