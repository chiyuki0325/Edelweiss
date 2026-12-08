package ink.chyk.edelweiss.config

import com.sksamuel.hoplite.ConfigResult
import com.sksamuel.hoplite.DecoderContext
import com.sksamuel.hoplite.Node
import com.sksamuel.hoplite.StringNode
import com.sksamuel.hoplite.decoder.IntDecoder
import com.sksamuel.hoplite.decoder.LongDecoder
import com.sksamuel.hoplite.decoder.NonNullableLeafDecoder
import kotlin.reflect.KType

private val UNDERSCORE_INTEGER_PATTERN = Regex("^[+-]?\\d+(_\\d+)+$")

private fun Node.normalizeUnderscoreInteger(): Node =
    if (this is StringNode && UNDERSCORE_INTEGER_PATTERN.matches(value)) {
        copy(value = value.replace("_", ""))
    } else {
        this
    }

/**
 * 支持在 YAML 中用下划线分隔大整数（如 `128_000`）。
 *
 * Hoplite 的 YAML 解析器走 SnakeYAML 底层事件流，不经过类型构造器，
 * 下划线整数会以原始字符串抵达内置 [IntDecoder] 并触发解析失败。
 */
object UnderscoreIntDecoder : NonNullableLeafDecoder<Int> {
    private val delegate = IntDecoder()

    override fun supports(type: KType): Boolean = type.classifier == Int::class

    override fun safeLeafDecode(
        node: Node,
        type: KType,
        context: DecoderContext,
    ): ConfigResult<Int> = delegate.safeLeafDecode(node.normalizeUnderscoreInteger(), type, context)
}

/** 支持在 YAML 中用下划线分隔 `Long` 整数（如 `200_000`），原因同 [UnderscoreIntDecoder]。 */
object UnderscoreLongDecoder : NonNullableLeafDecoder<Long> {
    private val delegate = LongDecoder()

    override fun supports(type: KType): Boolean = type.classifier == Long::class

    override fun safeLeafDecode(
        node: Node,
        type: KType,
        context: DecoderContext,
    ): ConfigResult<Long> = delegate.safeLeafDecode(node.normalizeUnderscoreInteger(), type, context)
}
