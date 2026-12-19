package ink.chyk.edelweiss.adapter.onebot

import ink.chyk.edelweiss.adapter.onebot.persistence.OneBotInboxRepository
import ink.chyk.edelweiss.chat.model.ChatEvent
import ink.chyk.edelweiss.chat.model.ChatEventPayload
import ink.chyk.edelweiss.chat.model.StoredChatEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

/**
 * 按chat将持久化收件箱中的OneBot原始事件转换、入库并发布。
 *
 * 成员查询或合并转发查询失败时，原始数据仍需保留供恢复；内存Channel只负责唤醒，不承载消息本身。
 * 每个chat严格按接收顺序处理队头：转换失败先延后重试，尝试次数用尽后降级转换入库，
 * 保证同一个chat内入库顺序等于接收顺序，压缩游标不会被后到的事件越过。
 */
internal class OneBotIngress(
    private val chatIds: Set<String>,
    private val inbox: OneBotInboxRepository,
    private val transform: suspend (JsonObject, Instant) -> ChatEvent?,
    /** 不发起平台查询、不归档媒体的转换；纯本地处理，原始事件按自带的字段入库。 */
    private val transformDegraded: suspend (JsonObject, Instant) -> ChatEvent?,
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
        // 队头可能正被一条转换失败的事件占着；等不到就记日志返回，消息已经发出，事件稍后跟着队头入库。
        var settled = false
        withTimeoutOrNull(SUBMIT_WAIT_MS) {
            while (!stopped && inbox.failures(id) != null) delay(100)
            settled = !stopped
        }
        if (!settled) logger.warn("OneBot sent message is still pending in the inbox: id={}", id)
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
            val item = inbox.head(chatId)
            if (item == null) {
                withTimeoutOrNull(1_000) { signals.getValue(chatId).receive() }
                continue
            }
            val waitMs = item.retryAtMs - Clock.System.now().toEpochMilliseconds()
            if (waitMs > 0) {
                delay(waitMs)
                continue
            }
            val persisted = try {
                val messageId = if (item.raw.text("post_type") in setOf("message", "message_sent"))
                    item.raw.requiredText("message_id") else null
                if (messageId != null && messageId in seen) {
                    inbox.discard(item.id)
                    continue
                }
                val event = transformHead(item)
                if (event == null) {
                    inbox.discard(item.id)
                    continue
                }
                val stored = inbox.commit(item.id, event)
                // 发送API只返回消息ID，主动补入的消息与NapCat自报消息会在这里相遇。
                val persisted = stored.event
                if (persisted.payload is ChatEventPayload.Message) {
                    seen += persisted.payload.messageId
                    if (seen.size > 10_000) seen.remove(seen.first())
                }
                stored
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

    /**
     * 转换队头。预算内重试用尽后：还有尝试次数就抛出去让调用方延后重试；
     * 次数用尽就降级转换入库，降级也失败说明原始数据本身不可用，丢弃并记日志，队头必须前进。
     */
    private suspend fun transformHead(item: OneBotInboxRepository.Pending): ChatEvent? = try {
        transformWithBudget(item)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (item.failures + 1 < MAX_TRANSFORM_ATTEMPTS) throw error
        logger.warn(
            "OneBot event transform attempts exhausted; degrading (id={}, error={})",
            item.id, error.javaClass.simpleName,
        )
        try {
            transformDegraded(item.raw, item.receivedAt)
        } catch (degraded: CancellationException) {
            throw degraded
        } catch (degraded: Exception) {
            logger.error("OneBot event cannot be transformed even without enrichment; discarding (id={})", item.id, degraded)
            null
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
                // 单次尝试沿用旧版九十秒转换预算；总尝试次数由 MAX_TRANSFORM_ATTEMPTS 封顶。
                if (started.elapsedNow().inWholeMilliseconds + retryDelayMs >= 90_000) {
                    throw error
                }
                logger.warn("OneBot event transform failed; retrying in {} ms", retryDelayMs)
                delay(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000)
            }
        }
    }

    private companion object {
        /** 队头完整转换的尝试次数；用尽后降级转换。 */
        const val MAX_TRANSFORM_ATTEMPTS = 2
        /** 自己发消息后等收件箱处理完的上限；队头被占住时不再一直等。 */
        const val SUBMIT_WAIT_MS = 5_000L
    }
}
