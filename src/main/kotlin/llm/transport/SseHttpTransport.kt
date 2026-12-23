package ink.chyk.edelweiss.llm.transport

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

data class SseFrame(
    val event: String? = null,
    val data: String,
    val id: String? = null,
)

class LlmHttpException(
    val url: String,
    val status: Int,
    val requestBytes: Int,
    val responseHeaders: Map<String, String>,
    val responseBody: String,
) : RuntimeException(
    buildString {
        append("LLM API returned HTTP ").append(status)
        append(" for ").append(url)
        append(" (request ").append(requestBytes).append(" bytes)")
        if (responseHeaders.isNotEmpty()) {
            append("; response headers: ")
            append(responseHeaders.entries.joinToString(", ") { "${it.key}=${it.value}" })
        }
        if (responseBody.isEmpty()) {
            append("; response body is empty")
        } else {
            append("; response body: ").append(responseBody.take(MAX_ERROR_BODY_CHARS))
        }
    },
) {
    private companion object {
        const val MAX_ERROR_BODY_CHARS = 4096
    }
}

class SseHttpTransport(
    private val httpClient: HttpClient,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun post(
        url: String,
        timeoutSec: Long?,
        headers: HeadersBuilder.() -> Unit,
        body: JsonObject,
    ): Flow<SseFrame> = flow {
        val requestBody = body.toString()
        val requestBytes = requestBody.encodeToByteArray().size
        logger.info(
            "LLM HTTP request: url={} bytes={} keys={}",
            url, requestBytes, body.keys,
        )
        val request = suspend {
            httpClient.preparePost(url) {
                contentType(ContentType.Application.Json)
                headers(headers)
                setBody(requestBody)
            }.execute { response ->
                if (response.status.value !in 200..299) {
                    val responseHeaders = response.headers.entries()
                        .associate { (name, values) -> name to values.joinToString(",") }
                    throw LlmHttpException(
                        url = url,
                        status = response.status.value,
                        requestBytes = requestBytes,
                        responseHeaders = responseHeaders,
                        responseBody = response.bodyAsText(),
                    )
                }

                val channel = response.bodyAsChannel()
                var event: String? = null
                var id: String? = null
                val data = mutableListOf<String>()

                suspend fun emitFrame() {
                    if (data.isNotEmpty()) {
                        emit(
                            SseFrame(
                                event = event,
                                data = data.joinToString("\n"),
                                id = id,
                            ),
                        )
                    }
                    event = null
                    data.clear()
                }

                var firstLine = true
                while (true) {
                    val raw = channel.readLine() ?: break
                    val line = if (firstLine) raw.removePrefix("\uFEFF") else raw
                    firstLine = false
                    if (line.isEmpty()) {
                        emitFrame()
                        continue
                    }
                    if (line.startsWith(':')) {
                        continue
                    }

                    val separator = line.indexOf(':')
                    val field = if (separator == -1) line else line.substring(0, separator)
                    val value = if (separator == -1) {
                        ""
                    } else {
                        line.substring(separator + 1).removePrefix(" ")
                    }

                    when (field) {
                        "event" -> event = value
                        "data" -> data += value
                        "id" -> id = value
                    }
                }
                emitFrame()
            }
        }

        if (timeoutSec == null) {
            request()
        } else {
            require(timeoutSec > 0) {
                "timeoutSec must be positive"
            }
            withTimeout(timeoutSec.seconds) {
                request()
            }
        }
    }
}
