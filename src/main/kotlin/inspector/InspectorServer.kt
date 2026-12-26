package ink.chyk.edelweiss.inspector

import ink.chyk.edelweiss.EdelweissApp
import ink.chyk.edelweiss.agent.Agent
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.close
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

internal class InspectorServer(
    private val app: EdelweissApp,
    private val auth: InspectorAuth,
    private val events: InspectorEvents,
) : AutoCloseable {
    private val port = auth.config.port
    private val queries = InspectorQueries(app)
    private val engine = embeddedServer(CIO, host = "127.0.0.1", port = port) {
        inspectorAccess(auth)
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
        val sandboxes = SandboxQueries(app.chatSessionRegistry.workspaces)
        val reports = InspectorReports(this, sandboxes, queries, events.modelChanges)
        routing {
            staticResources("/", "inspector")
            sessions(auth)
            route("/api") {
                install(auth.protectedApi())
                sandboxRoutes(sandboxes)
                get("/models") {
                    if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
                    val hours = (call.request.queryParameters["hours"] ?: "24").toIntOrNull()
                    if (hours == null || hours !in 1..720) {
                        call.respondText("Expected hours in 1..720", status = HttpStatusCode.BadRequest)
                        return@get
                    }
                    call.reply(queries.models(queries.usage(hours)))
                }
                get("/topology") { call.reply(json(queries.topology().forChat(call.session.chatId))) }
                get("/requests") {
                    if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
                    val params = call.request.queryParameters
                    val before = params["before"]?.toLongOrNull()
                    val hours = (params["hours"] ?: "24").toIntOrNull()
                    if (hours == null || hours !in 1..720 || ("before" in params && (before == null || before < 1))) {
                        call.respondText("Expected hours in 1..720 and before > 0", status = HttpStatusCode.BadRequest)
                        return@get
                    }
                    call.reply(queries.requests(params["agentId"], params["chatId"], before, hours, params["issues"] == "true"))
                }
                get("/clients/{id}") {
                    if (!call.session.admin) return@get call.respond(HttpStatusCode.Forbidden)
                    call.reply(queries.client(call.id))
                }
                get("/adapters/{id}") {
                    if (!call.session.permits(call.id)) return@get call.respond(HttpStatusCode.Forbidden)
                    call.reply(queries.adapter(call.id))
                }
                get("/chats/{id}") {
                    if (!call.session.permits(call.id)) return@get call.respond(HttpStatusCode.Forbidden)
                    call.reply(app.chatSessionRegistry.find(call.id)?.let(queries::chat))
                }
                get("/chats/{id}/timeline") {
                    if (!call.session.permits(call.id)) return@get call.respond(HttpStatusCode.Forbidden)
                    call.reply(app.chatSessionRegistry.find(call.id)?.let { json(it.recentHistory()) })
                }
                suspend fun ApplicationCall.history(read: suspend (String, Long?, Int) -> JsonElement?) {
                    val chat = session.chatId
                    if (chat != null && app.agentRegistry.find(id)?.chatId != chat &&
                        id !in app.agentMessages.childIds("chat:$chat")) return respond(HttpStatusCode.Forbidden)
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
                            val agent = app.agentRegistry.find(call.id)
                            if (!call.session.admin && agent?.chatId != call.session.chatId) {
                                return@get call.respond(HttpStatusCode.Forbidden)
                            }
                            call.reply(agent?.let { read(it) })
                        }
                    }
                    detail("") { queries.agent(it) }
                    detail("context") { it.lastRequest?.toJson() ?: JsonNull }
                    detail("tasks") { queries.tasks(it) }
                    detail("mailbox") { queries.mailbox(it) }
                }
                webSocket("/events") {
                    val session = call.session
                    val expiry = launch {
                        val expires = session.expires
                        if (expires == null) session.revoked.await()
                        else withTimeoutOrNull(expires - Clock.System.now()) { session.revoked.await() }
                        this@webSocket.close()
                    }
                    try {
                        events.connect(session, queries) { app.agentRegistry.find(it)?.chatId }.use { it.serve(this, reports) }
                    } finally {
                        expiry.cancel()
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

internal suspend fun ApplicationCall.reply(body: JsonElement?) {
    if (body == null) respondText("Not found", status = HttpStatusCode.NotFound)
    else respondText(body.toString(), ContentType.Application.Json)
}
