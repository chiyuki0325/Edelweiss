package ink.chyk.edelweiss.llm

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

internal class RetrySignal(val nextCall: LlmCall) : Exception() {
    override fun fillInStackTrace(): Throwable = this
}
