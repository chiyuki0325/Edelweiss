package ink.chyk.edelweiss.adapter

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 当前聊天平台的原生 API 描述；由平台适配器提供，工具层只负责透出和调用。 */
data class PlatformApiSpec(
    val description: String,
    val methodDescription: String,
    val paramsDescription: String,
)

/** 允许当前 chat 直接调用平台原生 API 的适配器能力。 */
interface PlatformApiAdapter : Adapter {
    val platformApiSpec: PlatformApiSpec

    /** 调用原生 API；[method] 和 [params] 已经过平台实现的目标补全与安全过滤。 */
    suspend fun callPlatformApi(method: String, params: JsonObject): JsonElement
}

class PlatformApiException(message: String) : Exception(message)

private val SENSITIVE_PARAM_KEY = Regex(
    "^(?:token|api[_-]?key|access[_-]?token|secret|password|authorization|auth|cookie|cookies|session|" +
        "api[_-]?hash|bot[_-]?token|credentials?)$",
    RegexOption.IGNORE_CASE,
)

/**
 * 拒绝凭证类参数，避免模型把平台密钥或会话信息通过原生 API 传进请求。
 *
 * 规则作用于整个 JSON 参数树，键名按平台常见写法归一化后匹配。
 */
internal fun rejectSensitivePlatformApiParams(params: JsonObject) {
    rejectSensitivePlatformApiValue(params, "")
}

private fun rejectSensitivePlatformApiValue(value: JsonElement, path: String) {
    when (value) {
        is JsonObject -> for ((key, child) in value) {
            val childPath = if (path.isEmpty()) key else "$path.$key"
            if (SENSITIVE_PARAM_KEY.matches(key)) {
                throw PlatformApiException("Refusing to pass credential-like parameter \"$childPath\"")
            }
            rejectSensitivePlatformApiValue(child, childPath)
        }

        is JsonArray -> value.forEachIndexed { index, child ->
            rejectSensitivePlatformApiValue(child, "$path[$index]")
        }

        is JsonPrimitive -> Unit
    }
}

/** 把已知密钥从平台返回文本中抹掉，防止错误信息和 API 结果泄漏凭据。 */
internal fun redactSecrets(text: String, secrets: Collection<String>): String {
    var result = text
    for (secret in secrets.filter { it.isNotBlank() }.sortedByDescending { it.length }) {
        result = result.replace(secret, "[REDACTED]")
    }
    return result
}

/** 递归脱敏 JSON 结果中的字符串值，保持原始结构和字段类型。 */
internal fun redactPlatformApiResult(element: JsonElement, secrets: Collection<String>): JsonElement {
    val active = secrets.filter { it.isNotBlank() }
    if (active.isEmpty()) return element
    return when (element) {
        is JsonObject -> JsonObject(element.mapValues { (_, value) -> redactPlatformApiResult(value, active) })
        is JsonArray -> JsonArray(element.map { value -> redactPlatformApiResult(value, active) })
        is JsonPrimitive -> if (element.isString) {
            JsonPrimitive(redactSecrets(element.content, active))
        } else {
            element
        }
    }
}
