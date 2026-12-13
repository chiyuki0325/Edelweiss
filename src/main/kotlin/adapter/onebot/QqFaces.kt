package ink.chyk.edelweiss.adapter.onebot

import kotlinx.serialization.json.*

/**
 * QQ 系统表情 ID（AQLid）到描述的查表，数据来自 classpath 下的 `onebot/qq-face-config.json`。
 */
object QqFaces {
    private val descriptions: Map<String, String> by lazy {
        val resource = requireNotNull(QqFaces::class.java.getResourceAsStream("/onebot/qq-face-config.json")) {
            "Missing resource: onebot/qq-face-config.json"
        }
        val sysface = oneBotJson.parseToJsonElement(resource.reader().use { it.readText() })
            .jsonObject.getValue("sysface").jsonArray
        sysface.associate { entry ->
            val face = entry.jsonObject
            face.getValue("AQLid").jsonPrimitive.content to face.getValue("QDes").jsonPrimitive.content
        }
    }

    /** 返回表情描述（例如 "/汪汪"）；未收录的 ID 返回 null。 */
    fun describe(aqlId: String): String? = descriptions[aqlId]
}
