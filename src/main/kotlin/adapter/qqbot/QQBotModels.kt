package ink.chyk.edelweiss.adapter.qqbot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal val qqBotJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

@Serializable
data class QQBotAuthor(
    val id: String? = null,
    @SerialName("user_openid") val userOpenid: String? = null,
    @SerialName("member_openid") val memberOpenid: String? = null,
    val username: String? = null,
    @SerialName("member_nickname") val memberNickname: String? = null,
    val bot: Boolean = false,
    @SerialName("member_role") val memberRole: String? = null,
)

@Serializable
data class QQBotAttachment(
    @SerialName("content_type") val contentType: String? = null,
    val url: String? = null,
    val filename: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val size: Long? = null,
    @SerialName("voice_wav_url") val voiceWavUrl: String? = null,
    @SerialName("asr_refer_text") val asrReferText: String? = null,
)

@Serializable
data class QQBotMention(
    val id: String? = null,
    @SerialName("member_openid") val memberOpenid: String? = null,
    val username: String? = null,
    @SerialName("member_nickname") val memberNickname: String? = null,
    val bot: Boolean = false,
    @SerialName("is_you") val isYou: Boolean = false,
    val scope: String? = null,
)

@Serializable
data class QQBotMessageScene(
    val ext: List<String> = emptyList(),
)

@Serializable
data class QQBotMsgElement(
    @SerialName("msg_idx") val msgIdx: String? = null,
    val content: String? = null,
    val attachments: List<QQBotAttachment> = emptyList(),
)

@Serializable
data class QQBotMessageEvent(
    val id: String,
    val content: String = "",
    val timestamp: String? = null,
    val author: QQBotAuthor,
    @SerialName("group_openid") val groupOpenid: String? = null,
    val attachments: List<QQBotAttachment> = emptyList(),
    val mentions: List<QQBotMention> = emptyList(),
    @SerialName("message_scene") val messageScene: QQBotMessageScene? = null,
    @SerialName("message_type") val messageType: Int? = null,
    @SerialName("msg_elements") val msgElements: List<QQBotMsgElement> = emptyList(),
)

@Serializable
data class QQBotMe(
    val id: String,
    val username: String = "",
    val bot: Boolean = true,
)

@Serializable
data class QQBotReadyUser(
    val id: String,
    val username: String = "",
    val bot: Boolean = true,
)

@Serializable
data class QQBotReadyData(
    @SerialName("session_id") val sessionId: String,
    val user: QQBotReadyUser? = null,
)

@Serializable
data class QQBotHelloData(
    @SerialName("heartbeat_interval") val heartbeatInterval: Long,
)

@Serializable
data class QQBotGroupInfo(
    @SerialName("group_name") val groupName: String? = null,
)

@Serializable
data class QQBotUserInfo(
    val username: String? = null,
)

@Serializable
data class QQBotMessageResponse(
    val id: String,
)

@Serializable
data class QQBotUploadPart(
    val index: Int,
    @SerialName("presigned_url") val presignedUrl: String,
)

@Serializable
data class QQBotUploadPrepareResponse(
    @SerialName("upload_id") val uploadId: String,
    @SerialName("block_size") val blockSize: Long,
    val parts: List<QQBotUploadPart> = emptyList(),
)

@Serializable
data class QQBotUploadResponse(
    @SerialName("file_uuid") val fileUuid: String? = null,
    @SerialName("file_info") val fileInfo: String,
    val ttl: Long? = null,
)
