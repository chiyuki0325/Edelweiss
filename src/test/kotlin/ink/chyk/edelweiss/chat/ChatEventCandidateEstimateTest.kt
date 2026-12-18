package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.renderer.Renderer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class ChatEventCandidateEstimateTest {
    private val chatId = "chat"
    private val at = Instant.parse("2026-01-01T00:00:00Z")
    private val renderer = Renderer()

    private fun stored(seq: Long, payload: ChatEventPayload) = StoredChatEvent(
        id = seq,
        seq = seq,
        event = ChatEvent(chatId, at, at, payload),
    )

    private fun message(id: String, text: String) =
        ChatEventPayload.Message(messageId = id, content = listOf(ChatContent.Text(text)))

    private fun edit(id: String, text: String) =
        ChatEventPayload.Edit(id, content = listOf(ChatContent.Text(text)), attachments = emptyList())

    private fun prefixTokens(projector: Projector, events: List<StoredChatEvent>): List<Long> {
        val nodeTokens = ArrayList<Long>()
        val result = ArrayList<Long>()
        for (event in events) {
            for (write in projector.accept(event.event, event.seq)) {
                while (nodeTokens.size <= write.index) nodeTokens += 0L
                val tokens = renderer.renderNode(write.node)?.let(TokenEstimator::estimateEntry) ?: 0L
                nodeTokens[write.index] = tokens
            }
            result += nodeTokens.sum()
        }
        return result
    }

    @Test
    fun fragileEditDeltaMatchesRenderedPrefixes() {
        val events = listOf(
            stored(1, message("m", "short")),
            stored(2, edit("m", "a much longer edited message ".repeat(50))),
            stored(3, message("n", "next")),
        )
        val candidates = estimateChatEventCandidates(FragileProjector(chatId), renderer, events)
        val prefixes = prefixTokens(FragileProjector(chatId), events)
        assertTrue(candidates[1].estimatedTokens > 0)
        assertEquals(prefixes, candidates.runningFold(0L) { sum, c -> sum + c.estimatedTokens }.drop(1))
    }

    @Test
    fun appendOnlyEditIsSeparateNode() {
        val events = listOf(
            stored(1, message("m", "short")),
            stored(2, edit("m", "a much longer edited message ".repeat(50))),
        )
        val candidates = estimateChatEventCandidates(AppendOnlyProjector(chatId), renderer, events)
        val prefixes = prefixTokens(AppendOnlyProjector(chatId), events)
        assertEquals(prefixes, candidates.runningFold(0L) { sum, c -> sum + c.estimatedTokens }.drop(1))
        assertTrue(candidates[1].estimatedTokens > 0)
    }
}
