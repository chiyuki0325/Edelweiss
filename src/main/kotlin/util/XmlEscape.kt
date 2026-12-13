package ink.chyk.edelweiss.util

/**
 * 拼装交给模型的伪 XML（`<message>`、`<runtime-event>`、`<active-background-tasks>` 等）时用的转义。
 *
 * 模型读的是文本，不做真正的 XML 解析，但尖括号和引号留在原文里会让它误判标签边界，
 * 所以这些字符统一转成实体。两种入口对应两种位置：
 * - [escapeXmlText] 用于标签之间的文本内容，引号原样保留，模型能读到用户原话里的引号；
 * - [escapeXmlAttr] 用于 `key="value"` 的属性值，必须转义双引号，否则内容里的 `"` 会提前闭合属性。
 *
 * 正文里的 Markdown 语法不在这里处理：平台客户端已经把用户手打的 `**一**` 渲染成加粗，
 * 模型收到的就该是加粗语义，加反斜杠反而会把用户真的打出来的格式弄丢。
 */
fun escapeXmlText(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}

/** 属性值转义，比 [escapeXmlText] 多处理双引号。 */
fun escapeXmlAttr(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(ch)
        }
    }
}

