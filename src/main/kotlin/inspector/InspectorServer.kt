package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.agent.Agent
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.http.content.staticResources
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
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
                    "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; frame-ancestors 'none'; base-uri 'none'",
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
        events.observeTopology(this, queries::topology)
        events.observeActivity(this)
        app.chatSessionRegistry.all.forEach { session ->
            events.observe(session, this)
            launch {
                queries.resolveTitle(session)
                events.refreshTopology()
            }
        }
        routing {
            staticResources("/", "inspector")
            route("/api") {
                get("/models") {
                    val hours = (call.request.queryParameters["hours"] ?: "24").toIntOrNull()
                    if (hours == null || hours !in 1..720) {
                        call.respondText("Expected hours in 1..720", status = HttpStatusCode.BadRequest)
                        return@get
                    }
                    call.reply(queries.models(hours))
                }
                get("/topology") { call.reply(json(queries.topology())) }
                get("/requests") {
                    val params = call.request.queryParameters
                    val before = params["before"]?.toLongOrNull()
                    val hours = (params["hours"] ?: "24").toIntOrNull()
                    if (hours == null || hours !in 1..720 || ("before" in params && (before == null || before < 1))) {
                        call.respondText("Expected hours in 1..720 and before > 0", status = HttpStatusCode.BadRequest)
                        return@get
                    }
                    call.reply(queries.requests(params["agentId"], params["chatId"], before, hours, params["issues"] == "true"))
                }
                get("/clients/{id}") { call.reply(queries.client(call.id)) }
                get("/adapters/{id}") { call.reply(queries.adapter(call.id)) }
                get("/chats/{id}") {
                    call.reply(app.chatSessionRegistry.find(call.id)?.let(queries::chat))
                }
                get("/chats/{id}/timeline") {
                    call.reply(app.chatSessionRegistry.find(call.id)?.let { json(it.recentHistory()) })
                }
                suspend fun ApplicationCall.history(read: suspend (String, Long?, Int) -> JsonElement?) {
                    val params = request.queryParameters
                    val before = params["before"]?.toLongOrNull()
                    val limit = (params["limit"] ?: "25").toIntOrNull()
                    if (limit == null || limit !in 1..100 || ("before" in params && (before == null || before < 1))) {
                        respondText("Expected before > 0 and limit in 1..100", status = HttpStatusCode.BadRequest)
                        return
                    }
                    reply(read(id, before, limit))
                }
                get("/agents/{id}/runs") { call.history(queries::runs) }
                get("/agents/{id}/steps") { call.history(queries::steps) }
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
                    events.connect().use { it.serve(this) }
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
