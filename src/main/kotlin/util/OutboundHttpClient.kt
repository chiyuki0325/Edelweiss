package ink.chyk.edelweiss.util

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.java.Java
import io.ktor.client.engine.okhttp.OkHttp
import java.net.Proxy
import java.net.http.HttpClient.Version
import java.util.concurrent.TimeUnit
import okhttp3.Protocol

internal fun outboundHttpClient(
    proxy: Proxy?,
    http1Only: Boolean = false,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    if (proxy == null) {
        return HttpClient(Java) {
            if (http1Only) engine { protocolVersion = Version.HTTP_1_1 }
            configure()
        }
    }

    return HttpClient(OkHttp) {
        engine {
            this.proxy = proxy
            config {
                if (http1Only) protocols(listOf(Protocol.HTTP_1_1))
                retryOnConnectionFailure(false)
                readTimeout(0, TimeUnit.MILLISECONDS)
                writeTimeout(0, TimeUnit.MILLISECONDS)
            }
        }
        configure()
    }
}
