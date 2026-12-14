package ink.chyk.edelweiss.adapter

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException

/** 平台媒体下载失败；[status] 为该次 HTTP 响应的状态码，没有拿到响应时为 null。 */
class MediaDownloadException(
    message: String,
    val status: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 下载一个已经由平台签好的媒体地址。
 *
 * 媒体地址可能携带登录凭据，所以失败的异常里只说明下载失败，不带地址，
 * 免得被调用方原样转述进模型上下文。调用方负责超时。
 */
suspend fun downloadUrl(url: String): ByteArray {
    require(url.startsWith("http://") || url.startsWith("https://")) { "Invalid media URL" }
    try {
        return HttpClient(Java).use { http ->
            http.prepareGet(url).execute { response ->
                if (!response.status.isSuccess()) {
                    throw MediaDownloadException("Media download failed (HTTP ${response.status.value})", response.status.value)
                }
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                val channel = response.bodyAsChannel()
                while (true) {
                    val count = channel.readAvailable(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: MediaDownloadException) {
        throw error
    } catch (_: Exception) {
        throw MediaDownloadException("Media download failed")
    }
}
