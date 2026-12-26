package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.adapter.markdown.renderTelegramHtml
import ink.chyk.edelweiss.config.ChatInspectorConfig
import ink.chyk.edelweiss.config.InspectorConfig
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject

class InspectorAuthTest {
    @Test
    fun `chat access lasts thirty minutes from redemption while admin stays signed in until logout`() {
        var now = Instant.fromEpochSeconds(0)
        val config = InspectorConfig(enabled = true, password = "admin-secret")
        val auth = InspectorAuth(config, object : Clock { override fun now() = now })
        val (adminKey, admin) = assertNotNull(auth.login("admin-secret", null))
        val ticket = auth.link("qqbot:group:test").substringAfter("#inspect=")
        now += 4.minutes
        val (chatKey, chat) = assertNotNull(auth.login(null, ticket))
        now += 29.minutes
        assertSame(chat, auth.lookup(chatKey))
        now += 1.minutes
        assertNull(auth.lookup(chatKey))
        assertTrue(chat.revoked.isCompleted)
        now += 365.days
        auth.link("onebot:1")
        assertNull(admin.expires)
        assertSame(admin, auth.lookup(adminKey))
        auth.logout(adminKey)
        assertTrue(admin.revoked.isCompleted)
        assertNull(auth.lookup(adminKey))
    }

    @Test
    fun `ticket is single use time limited and cannot grant admin`() {
        var now = Instant.fromEpochSeconds(0)
        val config = InspectorConfig(true, 13155, "https://example.org/desk/", "admin-secret")
        val auth = InspectorAuth(config, object : Clock { override fun now() = now })
        val link = auth.link("onebot:1")
        assertTrue(link.startsWith("https://example.org/desk/?node=chat%3Aonebot%3A1#inspect="))
        val html = renderTelegramHtml("[打开 Edelweiss Inspector]($link)")
        assertEquals("""<a href="$link">打开 Edelweiss Inspector</a>""", html.trim())
        val ticket = link.substringAfter("#inspect=")
        val (key, session) = assertNotNull(auth.login(null, ticket))
        assertFalse(session.admin)
        assertFalse(session.permits("onebot:2"))
        assertNull(auth.login(null, ticket))
        assertNull(auth.login("admin-secret", ticket))
        auth.logout(key)
        assertTrue(session.revoked.isCompleted)
        assertNull(auth.lookup(key))
        val expired = auth.link("onebot:1").substringAfter("#inspect=")
        now += 6.minutes
        assertNull(auth.login(null, expired))
        assertNull(auth.login("wrong", null))
        assertTrue(assertNotNull(auth.login("admin-secret", null)).second.admin)
        assertFailsWith<IllegalArgumentException> { InspectorConfig(enabled = true) }
        assertFalse(ChatInspectorConfig().allows("1"))
        assertTrue(ChatInspectorConfig(listOf("everyone")).allows("2"))
    }

    @Test
    fun `restricted sockets filter topology previews events and subscriptions`() = runBlocking {
        InspectorConnection("one", { if (it == "a") "one" else "other" }) {}.use { client ->
            val nodes = listOf(Node("a", "agent", "a", "A", chatId = "one"),
                Node("b", "agent", "b", "B", chatId = "other"))
            client.topology(Topology(nodes, listOf(Edge("a", "b", "child"))))
            client.activity(mapOf("a" to ActivityPreview("text", "public"), "b" to ActivityPreview("text", "private"))) {
                if (it == "a") "one" else "other"
            }
            client.publish(InspectorEvent("state", "other", "b"))
            client.command("""{"type":"subscribe","agentId":"b"}""")
            client.command("""{"type":"subscribe","report":"system","token":1}""")
            client.command("""{"type":"subscribe","agentId":"a"}""")
            val frames = withTimeout(2000) { client.frames.take(5).toList() }
            assertFalse(frames.first().toString().contains("\"b\""))
            assertEquals(setOf("a"), frames[1].getValue("activities").jsonObject.keys)
            assertEquals("\"error\"", frames[2]["type"].toString())
            assertEquals("\"error\"", frames[3]["type"].toString())
            assertEquals("\"subscribed\"", frames[4]["type"].toString())
        }
    }
}
