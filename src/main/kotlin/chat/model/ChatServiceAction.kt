package ink.chyk.edelweiss.chat.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ChatServiceAction {
    @Serializable
    @SerialName("members_joined")
    data class MembersJoined(
        val members: List<ChatUser>,
    ) : ChatServiceAction

    @Serializable
    @SerialName("member_left")
    data class MemberLeft(
        val member: ChatUser,
    ) : ChatServiceAction

    @Serializable
    @SerialName("mute_changed")
    data class MuteChanged(
        val member: ChatUser?,
        val muted: Boolean,
        val durationSeconds: Long? = null,
    ) : ChatServiceAction

    @Serializable
    @SerialName("member_role_changed")
    data class MemberRoleChanged(
        val member: ChatUser,
        val role: String,
    ) : ChatServiceAction

    @Serializable
    @SerialName("chat_renamed")
    data class ChatRenamed(
        val newTitle: String,
    ) : ChatServiceAction

    @Serializable
    @SerialName("chat_photo_changed")
    data object ChatPhotoChanged : ChatServiceAction

    @Serializable
    @SerialName("chat_photo_deleted")
    data object ChatPhotoDeleted : ChatServiceAction

    @Serializable
    @SerialName("message_pinned")
    data class MessagePinned(
        val messageId: String,
    ) : ChatServiceAction
}
