package ink.chyk.edelweiss.adapter.markdown

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TelegramRenderingTest {
    @Test
    fun `a list alone stays ordinary but a table promotes the whole message`() {
        val list = "- one\n- two"
        assertEquals(TelegramText.Standard("• one\n• two"), renderTelegramMessage(list))
        val table = "| a | b |\n| --- | ---: |\n| 1 | \$x_1\$ |"
        val rich = assertIs<TelegramText.Rich>(renderTelegramMessage("$list\n\n$table"))
        assertContains(rich.html, "<ul>")
        assertContains(rich.html, "<th>a</th>")
        assertContains(rich.html, """<td align="right"><tg-math>x_1</tg-math></td>""")
        assertEquals("<b>a</b> | <b>b</b>\n1 | <code>x_1</code>", renderTelegramHtml(table, false))
    }

    @Test
    fun `math preserves TeX and escapes HTML without interpreting Markdown`() {
        val formula = """\frac{a_1 * b_2}{c} < \text{中文ABC}"""
        val body = "\\begin{aligned}\nx &= 1 \\\\\n\n- y &= 2\n\\end{aligned}"
        val text = "a \$$formula\$\n$$\n$body\n$$\nb"
        val rich = assertIs<TelegramText.Rich>(renderTelegramMessage(text))
        assertEquals(
            "<p>a <tg-math>${formula.replace("<", "&lt;")}</tg-math></p>" +
                "<tg-math-block>${body.replace("&", "&amp;")}</tg-math-block><p>b</p>",
            rich.html,
        )
    }

    @Test
    fun `display math separates adjacent paragraphs without folding the rich message`() {
        val intro = "a".repeat(1025)
        val rich = assertIs<TelegramText.Rich>(renderTelegramMessage("$intro\n\$\$x^2\$\$\nafter"))
        assertEquals("<p>$intro</p><tg-math-block>x^2</tg-math-block><p>after</p>", rich.html)
        assertContains(assertIs<TelegramText.Standard>(renderTelegramMessage(intro)).html, "<blockquote expandable>")
    }

    @Test
    fun `prices escaped dollars and code never request math formatting`() {
        for (text in listOf("\$5 to \$10", "\\\$x\\\$", "`\$x\$`", "```js\n\$x\$\n```", "\\(x\\)", "unclosed \$x")) {
            assertIs<TelegramText.Standard>(renderTelegramMessage(text), text)
        }
    }
}
