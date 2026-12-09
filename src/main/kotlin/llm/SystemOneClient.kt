package ink.chyk.edelweiss.llm

import ink.chyk.edelweiss.config.SystemOneConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * System One 判别式打分接口客户端。
 *
 * 与 [LlmApi] 的流式对话/工具协议不同，System One 接收一份 `state`（文本或 JSON 对象）
 * 与若干具名判定问题 `questions`，单次非流式返回每个问题的结构化回答（目前支持 `noul` 概率打分）。
 * 复用共享 Ktor [HttpClient]，不跟随 POST 重定向以避免凭据泄露。
 */
class SystemOneClient(
    val config: SystemOneConfig,
    private val httpClient: HttpClient,
    private val json: Json,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** 发送一次分类判定请求；网络错误、非 2xx 响应或超时时抛异常。 */
    suspend fun query(
        state: JsonElement,
        questions: Map<String, SystemOneQuestion>,
    ): SystemOneResult {
        require(questions.isNotEmpty()) { "System One query requires at least one question" }

        val requestBody = buildJsonObject {
            put("model", config.model)
            put("state", state)
            put(
                "questions",
                buildJsonObject {
                    for ((key, question) in questions) {
                        put(key, question.toJson())
                    }
                },
            )
        }

        val responseBody = withTimeoutOrNull(config.timeoutMs.milliseconds) {
            val response = httpClient.post(config.endpoint) {
                header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                contentType(ContentType.Application.Json)
                setBody(requestBody.toString())
            }
            val bodyText = response.bodyAsText()
            if (response.status.value !in 200..299) {
                throw SystemOneHttpException(
                    status = response.status.value,
                    responseBody = bodyText,
                )
            }
            bodyText
        } ?: throw SystemOneTimeoutException(config.timeoutMs)

        return parseResult(responseBody)
    }

    suspend fun query(
        state: String,
        questions: Map<String, SystemOneQuestion>,
    ): SystemOneResult = query(JsonPrimitive(state), questions)

    /**
     * 容错版查询：请求失败或超时时记录告警并返回 null，供写作审查等 fail-open 场景调用。
     */
    suspend fun queryOrNull(
        state: JsonElement,
        questions: Map<String, SystemOneQuestion>,
    ): SystemOneResult? = try {
        query(state, questions)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.warn("System One query failed: {}", error.message ?: error::class.simpleName)
        null
    }

    suspend fun queryOrNull(
        state: String,
        questions: Map<String, SystemOneQuestion>,
    ): SystemOneResult? = queryOrNull(JsonPrimitive(state), questions)

    private fun parseResult(responseBody: String): SystemOneResult {
        val root = json.parseToJsonElement(responseBody) as? JsonObject ?: return SystemOneResult(emptyMap())
        val rawAnswers = root["answers"] as? JsonObject ?: return SystemOneResult(emptyMap())

        val parsed = LinkedHashMap<String, SystemOneAnswer>(rawAnswers.size)
        for ((key, value) in rawAnswers) {
            val answerObj = value as? JsonObject ?: continue
            val type = answerObj["type"]?.jsonPrimitive?.contentOrNull
            when (type) {
                "noul" -> {
                    val score = answerObj["noul"]?.jsonPrimitive?.doubleOrNull
                    if (score != null && score.isFinite() && score in 0.0..1.0) {
                        parsed[key] = SystemOneAnswer.Noul(score)
                    } else {
                        logger.warn("System One returned an invalid noul score: question={}", key)
                    }
                }

                else -> {
                    logger.warn("System One returned unsupported answer type: question={} type={}", key, type)
                }
            }
        }
        return SystemOneResult(parsed)
    }
}

sealed interface SystemOneQuestion {
    fun toJson(): JsonObject

    /** 返回 `[0.0, 1.0]` 置信分数的 `noul` 判定问题。 */
    data class Noul(
        val instructions: String,
    ) : SystemOneQuestion {
        init {
            require(instructions.isNotBlank()) { "SystemOneQuestion.Noul instructions must not be blank" }
        }

        override fun toJson(): JsonObject = buildJsonObject {
            put("type", "noul")
            put("instructions", instructions)
        }
    }
}

sealed interface SystemOneAnswer {
    data class Noul(
        val score: Double,
    ) : SystemOneAnswer
}

data class SystemOneResult(
    val answers: Map<String, SystemOneAnswer>,
) {
    fun noulScore(question: String): Double? = (answers[question] as? SystemOneAnswer.Noul)?.score

    fun exceedsThreshold(question: String, threshold: Double): Boolean =
        (noulScore(question) ?: return false) > threshold
}

class SystemOneHttpException(
    val status: Int,
    val responseBody: String,
) : RuntimeException("System One API returned HTTP $status: $responseBody")

class SystemOneTimeoutException(
    val timeoutMs: Long,
) : RuntimeException("System One API request timed out after ${timeoutMs}ms")
