package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.database.repos.OneBotInboxRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * 按chat将持久化收件箱中的OneBot原始事件转换、入库并发布。
 *
 * 成员查询或合并转发查询失败时，原始数据仍需保留供恢复；内存Channel只负责唤醒，不承载消息本身。
 * 单次转换预算耗尽后延后重试，让同群后续消息能够继续处理。
 */
internal class OneBotIngress(
    private val chatIds: Set<String>,
    private val inbox: OneBotInboxRepository,
    private val transform: suspend (JsonObject, Instant) -> ChatEvent?,
    private val publish: suspend (StoredChatEvent) -> Unit,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val signals = chatIds.associateWith { Channel<Unit>(Channel.CONFLATED) }
    @Volatile private var stopped = false

    suspend fun enqueue(raw: JsonObject, receivedAt: Instant): Long? {
        val chatId = OneBotEventMapper.chatId(raw)?.takeIf { it in chatIds } ?: return null
        val id = inbox.append(chatId, raw, receivedAt)
        signals.getValue(chatId).trySend(Unit)
        return id
    }

    suspend fun submit(raw: JsonObject, receivedAt: Instant) {
        val id = enqueue(raw, receivedAt) ?: error("OneBot chat is not configured")
        while (true) {
            val failures = inbox.failures(id) ?: return
            check(!stopped) { "OneBot stopped after sending; its event is pending recovery" }
            check(failures == 0) {
                "OneBot message was sent, but its event is pending recovery"
            }
            delay(100)
        }
    }

    suspend fun run() {
        try {
            // 成员查询和合并转发查询的耗时不同；群内按接收顺序提交，慢群的网络请求不阻塞其他聊天。
            coroutineScope { chatIds.forEach { chatId -> launch { consume(chatId) } } }
        } finally {
            stopped = true
            signals.values.forEach { it.close() }
        }
    }

    private suspend fun consume(chatId: String) {
        val seen = LinkedHashSet<String>()
        while (currentCoroutineContext().isActive) {
            val item = inbox.next(chatId)
            if (item == null) {
                withTimeoutOrNull(1_000) { signals.getValue(chatId).receive() }
                continue
            }
            val persisted = try {
                val messageId = if (item.raw.text("post_type") in setOf("message", "message_sent"))
                    item.raw.requiredText("message_id") else null
                if (messageId != null && messageId in seen) {
                    inbox.discard(item.id)
                    continue
                }
                val event = transformWithBudget(item)
                if (event == null) {
                    inbox.discard(item.id)
                    continue
                }
                val eventId = inbox.commit(item.id, event)
                // 发送API只返回消息ID，主动补入的消息与NapCat自报消息会在这里相遇。
                if (event.payload is ChatEventPayload.Message) {
                    seen += event.payload.messageId
                    if (seen.size > 10_000) seen.remove(seen.first())
                }
                StoredChatEvent(eventId, event)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                inbox.defer(item, error)
                logger.error("OneBot event retained for recovery (id={}, error={})", item.id, error.javaClass.simpleName)
                continue
            }
            publish(persisted)
        }
    }

    private suspend fun transformWithBudget(item: OneBotInboxRepository.Pending): ChatEvent? {
        val started = TimeSource.Monotonic.markNow()
        var retryDelayMs = 1_000L
        while (true) {
            try {
                return transform(item.raw, item.receivedAt)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // QQ媒体引用会过期，无限重试可能一直堵住本群；沿用旧版九十秒转换预算。
                if (started.elapsedNow().inWholeMilliseconds + retryDelayMs >= 90_000) {
                    throw error
                }
                logger.warn("OneBot event transform failed; retrying in {} ms", retryDelayMs)
                delay(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000)
            }
        }
    }
}
