package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.config.InspectorConfig
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class InspectorSession(val chatId: String?, createdAt: Instant) {
    val revoked = CompletableDeferred<Unit>()
    val admin get() = chatId == null
    val lifetime = if (admin) null else 30.minutes
    val expires = lifetime?.let { createdAt + it }
    fun expired(now: Instant) = expires != null && expires <= now
    fun permits(chat: String) = admin || chatId == chat
    fun toJson() = buildJsonObject {
        put("admin", admin)
        put("chatId", chatId)
        put("expiresAt", expires?.toEpochMilliseconds())
    }
}

internal class InspectorAuth(val config: InspectorConfig, private val clock: Clock = Clock.System) {
    private val random = SecureRandom()
    private val tickets = mutableMapOf<String, Pair<String, Instant>>()
    private val sessions = mutableMapOf<String, InspectorSession>()
    private val failures = ArrayDeque<Instant>()

    private fun token() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    @Synchronized
    fun link(chatId: String): String {
        prune()
        val ticket = token()
        tickets[ticket] = chatId to (clock.now() + 5.minutes)
        val node = URLEncoder.encode("chat:$chatId", Charsets.UTF_8)
        return "${config.baseUrl}?node=$node#inspect=$ticket"
    }

    @Synchronized
    fun login(password: String?, ticket: String?): Pair<String, InspectorSession>? {
        prune()
        val chatId = when {
            ticket != null && password == null -> tickets.remove(ticket)?.first ?: return null
            password != null && ticket == null -> {
                if (failures.size >= 10) return null
                if (!MessageDigest.isEqual(password.toByteArray(), config.password.toByteArray())) {
                    failures.addLast(clock.now())
                    return null
                }
                failures.clear()
                null
            }
            else -> return null
        }
        val session = InspectorSession(chatId, clock.now())
        val key = token()
        sessions[key] = session
        return key to session
    }

    @Synchronized
    fun lookup(key: String?): InspectorSession? {
        val session = sessions[key] ?: return null
        if (!session.expired(clock.now())) return session
        logout(key)
        return null
    }

    @Synchronized
    fun logout(key: String?) {
        sessions.remove(key)?.revoked?.complete(Unit)
    }

    private fun prune() {
        val now = clock.now()
        tickets.entries.removeIf { it.value.second <= now }
        sessions.values.removeIf { it.expired(now) }
        while (failures.isNotEmpty() && failures.first() <= now - 1.minutes) failures.removeFirst()
    }
}
