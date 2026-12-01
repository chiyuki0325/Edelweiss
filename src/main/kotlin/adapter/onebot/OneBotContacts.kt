package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.models.ChatUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.*

internal class OneBotContacts(
    private val call: suspend (String, JsonObject) -> JsonElement,
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 10 * 60_000L,
    private val maxMembers: Int = 5_000,
) {
    private data class Member(val user: ChatUser, val expiresAt: Long)
    private val lock = Any()

    // 每条提及都查询成员会重复请求同一批人；十分钟有效期让改名和群名片变更能反映到后续消息。
    // 长期运行会接触越来越多群成员，因此按最近访问顺序保留五千条。
    private val members = LinkedHashMap<Pair<String, String>, Member>()
    private val memberRequests = mutableMapOf<Pair<String, String>, CompletableDeferred<ChatUser>>()
    private var remarks = emptyMap<String, String>()
    private var remarksExpireAt = 0L
    private var remarkRequest: CompletableDeferred<Map<String, String>>? = null

    suspend fun getGroupMember(groupId: String, userId: String): ChatUser {
        val key = groupId to userId
        var owner = false
        val request = synchronized(lock) {
            members.remove(key)?.let { cached ->
                if (cached.expiresAt > now()) {
                    members[key] = cached
                    return cached.user
                }
            }
            // 同一成员的并发查询共用一次RPC，失败后移除请求，下一次仍可重新查询。
            memberRequests.getOrPut(key) { owner = true; CompletableDeferred() }
        }
        if (!owner) return request.await()
        try {
            val data = call("get_group_member_info", buildJsonObject {
                put("group_id", groupId.toLong())
                put("user_id", userId.toLong())
            }).jsonObject
            val user = OneBotEventMapper.user(data, userId)
            synchronized(lock) {
                members[key] = Member(user, now() + ttlMs)
                while (members.size > maxMembers) members.remove(members.keys.first())
            }
            request.complete(user)
            return user
        } catch (error: Throwable) {
            request.completeExceptionally(error)
            throw error
        } finally {
            synchronized(lock) { memberRequests.remove(key) }
        }
    }

    // NapCat消息中的发送者信息不一定带好友备注，需要从好友列表补齐。
    // 多个聊天共用十分钟快照和正在进行的刷新，避免每条消息都重新拉取整份列表。
    suspend fun getFriendRemark(userId: String): String? {
        var owner = false
        val request = synchronized(lock) {
            if (remarksExpireAt > now()) return remarks[userId]
            remarkRequest ?: CompletableDeferred<Map<String, String>>().also {
                owner = true
                remarkRequest = it
            }
        }
        if (!owner) return request.await()[userId]
        try {
            val result = call("get_friend_list", JsonObject(emptyMap())).jsonArray.mapNotNull { entry ->
                val friend = entry.jsonObject
                val remark = friend.text("remark")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                friend.requiredText("user_id") to remark
            }.toMap()
            synchronized(lock) {
                remarks = result
                remarksExpireAt = now() + ttlMs
            }
            request.complete(result)
            return result[userId]
        } catch (error: Throwable) {
            request.completeExceptionally(error)
            throw error
        } finally {
            synchronized(lock) { remarkRequest = null }
        }
    }
}
