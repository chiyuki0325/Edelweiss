package ink.chyk.edelweiss.inspector

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readBuffer
import java.net.URI
import kotlin.time.Clock
import kotlinx.io.readString
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private val viewer = AttributeKey<InspectorSession>("InspectorSession")
internal val ApplicationCall.session get() = attributes[viewer]

@Serializable
private data class Login(val password: String? = null, val ticket: String? = null)

internal fun Application.inspectorAccess(auth: InspectorAuth) {
    val config = auth.config
    val url = URI(config.baseUrl)
    val origins = setOf(
        "http://localhost:${config.port}", "http://127.0.0.1:${config.port}", "${url.scheme}://${url.rawAuthority}",
    ).map { it.removeSuffix(if (it.startsWith("https:")) ":443" else ":80") }
    val hosts = origins.map { it.substringAfter("://") } + listOf("localhost:${config.port}", "127.0.0.1:${config.port}")
    install(createApplicationPlugin("InspectorAccess") {
        onCall { call ->
            val host = call.request.headers[HttpHeaders.Host]
            val origin = call.request.headers[HttpHeaders.Origin]
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Referrer-Policy", "no-referrer")
            call.response.header(
                "Content-Security-Policy",
                "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; font-src 'self' data:; frame-ancestors 'none'; base-uri 'none'",
            )
            if (host !in hosts || (origin != null && origin !in origins)) {
                call.respond(HttpStatusCode.Forbidden)
            }
        }
    })
}

private fun InspectorAuth.cookieName() = "edelweiss_inspector_${config.port}"

internal fun InspectorAuth.protectedApi() = createRouteScopedPlugin("InspectorSession") {
    onCall { call ->
        if (call.request.path() == "/api/session") return@onCall
        val session = lookup(call.request.cookies[cookieName()])
        if (session == null) call.respond(HttpStatusCode.Unauthorized)
        else call.attributes.put(viewer, session)
    }
}

internal fun Route.sessions(auth: InspectorAuth) {
    val url = URI(auth.config.baseUrl)
    val cookieName = auth.cookieName()
    fun ApplicationCall.setSession(value: String, seconds: Int) {
        response.cookies.append(Cookie(
            cookieName, value, encoding = CookieEncoding.RAW, maxAge = seconds,
            path = url.rawPath, secure = url.scheme == "https", httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ))
    }
    get("/api/session") {
        val session = auth.lookup(call.request.cookies[cookieName])
        if (session == null) call.respond(HttpStatusCode.Unauthorized) else call.reply(session.toJson())
    }
    post("/api/session") {
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return@post
        }
        val input = try {
            val body = call.receiveChannel().readBuffer(8193L)
            if (body.size > 8192) return@post call.respond(HttpStatusCode.PayloadTooLarge)
            inspectorJson.decodeFromString<Login>(body.readString())
        } catch (_: SerializationException) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        val login = auth.login(input.password, input.ticket)
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        auth.logout(call.request.cookies[cookieName])
        call.setSession(login.first, (login.second.expires - Clock.System.now()).inWholeSeconds.toInt())
        call.reply(login.second.toJson())
    }
    delete("/api/session") {
        auth.logout(call.request.cookies[cookieName])
        call.setSession("", 0)
        call.respond(HttpStatusCode.NoContent)
    }
}
