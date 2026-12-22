package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.agent.Agent
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

internal class InspectorServer(
    private val app: EdelweissApp,
    private val port: Int,
    private val events: InspectorEvents,
) : AutoCloseable {
    private val queries = InspectorQueries(app)
    private val engine = embeddedServer(CIO, host = "127.0.0.1", port = port) {
        val page = requireNotNull(javaClass.getResource("/inspector/index.html")).readText()
        val hosts = buildSet {
            add("localhost:$port")
            add("127.0.0.1:$port")
            if (port == 80) addAll(listOf("localhost", "127.0.0.1"))
        }
        install(createApplicationPlugin("InspectorLocalAccess") {
            onCall { call ->
                val host = call.request.headers[HttpHeaders.Host]
                val origin = call.request.headers[HttpHeaders.Origin]
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header(
                    "Content-Security-Policy",
                    "default-src 'self'; script-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'",
                )
                if (host !in hosts || (origin != null && origin != "http://$host")) {
                    call.respond(HttpStatusCode.Forbidden)
                }
            }
        })
        install(WebSockets) {
            pingPeriod = 20.seconds
            timeout = 20.seconds
            maxFrameSize = 4096
        }
        app.chatSessionRegistry.all.forEach { events.observe(it, this) }
        routing {
            get("/") { call.respondText(page, ContentType.Text.Html) }
            route("/api") {
                get("/topology") { call.reply(json(queries.topology())) }
                get("/clients/{id}") { call.reply(queries.client(call.id)) }
                get("/adapters/{id}") { call.reply(queries.adapter(call.id)) }
                get("/chats/{id}") {
                    call.reply(app.chatSessionRegistry.find(call.id)?.let(queries::chat))
                }
                get("/chats/{id}/timeline") {
                    call.reply(app.chatSessionRegistry.find(call.id)?.let { json(it.recentHistory()) })
                }
                get("/agents/{id}/steps") {
                    val params = call.request.queryParameters
                    val before = params["before"]?.toLongOrNull()
                    val limit = (params["limit"] ?: "25").toIntOrNull()
                    if (limit == null || limit !in 1..100 || ("before" in params && (before == null || before < 1))) {
                        call.respondText("Expected before > 0 and limit in 1..100", status = HttpStatusCode.BadRequest)
                        return@get
                    }
                    call.reply(queries.steps(call.id, before, limit))
                }
                route("/agents/{id}") {
                    fun Route.detail(path: String, read: suspend (Agent) -> JsonElement) {
                        get(path) {
                            call.reply(app.agentRegistry.find(call.id)?.let { read(it) })
                        }
                    }
                    detail("") { queries.agent(it) }
                    detail("context") { it.lastRequest?.toJson() ?: JsonNull }
                    detail("tasks") { queries.tasks(it) }
                    detail("mailbox") { queries.mailbox(it) }
                }
                webSocket("/events") {
                    val sender = launch {
                        events.stream.collect { send(inspectorJson.encodeToString(it)) }
                    }
                    try {
                        for (frame in incoming) {
                            close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Read-only stream"))
                            break
                        }
                    } finally {
                        sender.cancel()
                    }
                }
            }
        }
    }

    fun start() {
        engine.start(wait = false)
        LoggerFactory.getLogger(javaClass).info("Inspector listening on http://127.0.0.1:{}/", port)
    }

    override fun close() = engine.stop(0, 1_000)
}

private val ApplicationCall.id get() = requireNotNull(parameters["id"])

private suspend fun ApplicationCall.reply(body: JsonElement?) {
    if (body == null) respondText("Not found", status = HttpStatusCode.NotFound)
    else respondText(body.toString(), ContentType.Application.Json)
}
