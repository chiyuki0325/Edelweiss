package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.TypingAdapter
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * 一次运行期间替机器人续上的「正在输入」指示器。
 *
 * 指示器只在本次运行的第一个 step 之后、且循环还会继续时才开始发；每次 `send_message`
 * 开始执行时暂停，只有它带着 `still_working` 结束时才恢复。运行结束、会话关闭时停止。
 * Telegram 服务端一次 typing 驻留五秒，所以这里每 5 秒续一次就够，不用高频发送。
 */
class WorkingTypingIndicator(
    private val adapter: TypingAdapter,
    private val scope: CoroutineScope,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val lock = Any()

    /** 第一个 step 之后循环仍会继续，本次运行允许显示指示器。 */
    private var eligible = false

    /** 正在发送消息，或最近一次发送消息没要求继续。 */
    private var suppressed = false
    private var job: Job? = null

    fun onStepCompleted(stepNumber: Int, willContinue: Boolean): Unit = synchronized(lock) {
        if (stepNumber != 1 || !willContinue) return
        eligible = true
        updateLocked()
    }

    fun onSendMessageStarted(): Unit = synchronized(lock) {
        suppressed = true
        updateLocked()
    }

    fun onSendMessageEnded(stillWorking: Boolean): Unit = synchronized(lock) {
        if (stillWorking) suppressed = false
        updateLocked()
    }

    fun onRunEnded(): Unit = synchronized(lock) {
        eligible = false
        suppressed = false
        updateLocked()
    }

    override fun close() = onRunEnded()

    private fun updateLocked() {
        val shouldSend = eligible && !suppressed
        if (shouldSend) {
            if (job?.isActive != true) {
                job = scope.launch { sendLoop() }
            }
        } else {
            job?.cancel()
            job = null
        }
    }

    private suspend fun sendLoop() {
        while (true) {
            try {
                adapter.sendTyping()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Failed to send typing indicator: chatId={}", adapter.chatId, error)
            }
            delay(SEND_INTERVAL)
        }
    }

    companion object {
        private val SEND_INTERVAL = 5.seconds
    }
}
