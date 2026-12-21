package ink.chyk.edelweiss.config

import com.sksamuel.hoplite.ConfigFailure
import com.sksamuel.hoplite.ConfigResult
import com.sksamuel.hoplite.DecoderContext
import com.sksamuel.hoplite.Node
import com.sksamuel.hoplite.StringNode
import com.sksamuel.hoplite.decoder.NonNullableLeafDecoder
import com.sksamuel.hoplite.fp.invalid
import com.sksamuel.hoplite.fp.valid
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URISyntaxException
import kotlin.reflect.KType

internal object ProxyDecoder : NonNullableLeafDecoder<Proxy> {
    override fun supports(type: KType): Boolean = type.classifier == Proxy::class

    override fun safeLeafDecode(node: Node, type: KType, context: DecoderContext): ConfigResult<Proxy> {
        fun invalidProxy(reason: String = "必须是 http://host:port 或 socks5://host:port 格式的代理地址") =
            ConfigFailure.Generic("${node.path.flatten()} $reason").invalid()

        if (node !is StringNode) return invalidProxy()
        val uri = try {
            URI(node.value)
        } catch (_: URISyntaxException) {
            return invalidProxy()
        }
        val proxyType = when (uri.scheme?.lowercase()) {
            "http" -> Proxy.Type.HTTP
            "socks5" -> Proxy.Type.SOCKS
            else -> return invalidProxy()
        }
        val host = uri.host ?: return invalidProxy()
        if (uri.port !in 1..65535) return invalidProxy("必须指定 1 到 65535 之间的代理端口")
        if (uri.rawUserInfo != null) return invalidProxy("不支持带用户名或密码的代理地址")
        if (uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in listOf("", "/")) {
            return invalidProxy()
        }

        return Proxy(proxyType, InetSocketAddress.createUnresolved(host, uri.port)).valid()
    }
}
