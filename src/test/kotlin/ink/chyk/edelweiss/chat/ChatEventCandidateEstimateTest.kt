package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.adapter.models.ChatContent
import ink.chyk.edelweiss.adapter.models.ChatEvent
import ink.chyk.edelweiss.adapter.models.ChatEventPayload
import ink.chyk.edelweiss.adapter.models.ChatServiceAction
import ink.chyk.edelweiss.adapter.models.ChatUser
import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import ink.chyk.edelweiss.agent.TimelineCursor
import ink.chyk.edelweiss.agent.TokenEstimator
import ink.chyk.edelweiss.llm.LlmInputContent
import ink.chyk.edelweiss.llm.LlmMessage
import ink.chyk.edelweiss.projector.AppendOnlyProjector
import ink.chyk.edelweiss.projector.FragileProjector
import ink.chyk.edelweiss.projector.Projector
import ink.chyk.edelweiss.renderer.Renderer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test
    fun sliceChatEventsWithSkipUpToPreservesTitleAndUserState() {
        val aliceOld = ChatUser(id = "u1", displayName = "AliceOld", isBot = false, username = "alice")
        val aliceNew = ChatUser(id = "u1", displayName = "AliceNew", isBot = false, username = "alice")
        val events = listOf(
            stored(1, ChatEventPayload.Service(ChatServiceAction.ChatRenamed("New Group Name"))),
            stored(2, ChatEventPayload.Message(messageId = "m1", sender = aliceOld, content = listOf(ChatContent.Text("very old")))),
            stored(3, ChatEventPayload.Message(messageId = "m2", sender = aliceNew, content = listOf(ChatContent.Text("still skipped")))),
            stored(4, ChatEventPayload.Message(messageId = "m3", sender = aliceNew, content = listOf(ChatContent.Text("kept for summary")))),
            stored(5, ChatEventPayload.Message(messageId = "m4", sender = aliceNew, content = listOf(ChatContent.Text("working window")))),
        )

        val sliced = sliceChatEvents(
            newProjector = { title, users -> FragileProjector(chatId, title, users) },
            renderer = renderer,
            stored = events,
            initialState = ChatProjectionState(chatTitle = "Old Group Name"),
            upTo = TimelineCursor.of(4),
            skipUpTo = TimelineCursor.of(3),
        )

        val rendered = sliced.entries.flatMap { it.toMessages() }
            .filterIsInstance<LlmMessage.User>()
            .flatMap { it.content }
            .filterIsInstance<LlmInputContent.Text>()
            .joinToString("\n") { it.text }

        assertFalse(rendered.contains("very old"))
        assertFalse(rendered.contains("still skipped"))
        assertTrue(rendered.contains("kept for summary"))
        assertFalse(rendered.contains("working window"))
        assertEquals("New Group Name", sliced.state.chatTitle)
        assertEquals("AliceNew", sliced.state.users["u1"]?.user?.displayName)
    }
}
