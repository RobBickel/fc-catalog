package com.firechannel.catalog

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable data class TransitionRequest(val to: String, val reason: String? = null)
@Serializable data class Problem(val type: String, val title: String, val status: Int, val detail: String? = null)

private suspend fun ApplicationCall.problem(status: HttpStatusCode, type: String, detail: String? = null) =
    respondText(Json.encodeToString(Problem.serializer(), Problem(type, status.description, status.value, detail)), ContentType.parse("application/problem+json"), status)

private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

/**
 * Read API (fc-contracts openapi/catalog.yaml) for apps: published titles only.
 * Admin API (fc-contracts openapi/catalog-admin.yaml) behind an admin token; roles come with the admin UI (§6.3).
 * assetsDir: catalog-relative artwork (and in dev, packaged media) served under /v1/; production puts a CDN in front.
 */
/**
 * The resolved home screen is the same for every viewer (non-personal), so it's cached. When it expires, viewers keep
 * getting the previous one while a single background refresh runs (no viewer waits on a rebuild). An admin write clears
 * it, so a takedown is gone from the very next request.
 */
class HomeCache(private val store: CatalogStore, private val ttlMs: Long = 30_000) {
    @Volatile private var cached: Pair<Long, Home>? = null
    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    fun get(): Home {
        val c = cached ?: return rebuild()
        if (System.currentTimeMillis() - c.first >= ttlMs && refreshing.compareAndSet(false, true))
            Thread { try { rebuild() } finally { refreshing.set(false) } }.apply { isDaemon = true }.start()
        return c.second
    }
    @Synchronized private fun rebuild(): Home = store.home().also { cached = System.currentTimeMillis() to it }
    fun clear() { cached = null }
}

fun Application.module(store: CatalogStore, adminToken: String, assetsDir: File? = null) {
    val home = HomeCache(store)
    // Defaults are sent (a rail's kind and ranking default to editorial; clients must see them); nulls are left out.
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }) }

    suspend fun ApplicationCall.isAdmin(): Boolean {
        val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim()
        if (token != null && constantTimeEquals(token, adminToken)) return true
        problem(HttpStatusCode.Unauthorized, "unauthenticated"); return false
    }

    routing {
        get("/health") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }

        get("/v1/home") { call.respond(home.get()) }
        get("/v1/titles/{id}") {
            val rec = store.get(call.parameters["id"]!!)?.takeIf { it.status == Status.PUBLISHED }
                ?: return@get call.problem(HttpStatusCode.NotFound, "not_found")
            call.respond(rec.title)
        }
        if (assetsDir != null) staticFiles("/v1", assetsDir) { exclude { it.name.endsWith(".json") } }

        route("/admin/v1") {
            get("/titles") {
                if (!call.isAdmin()) return@get
                val p = call.request.queryParameters
                val sort = p["sort"] ?: "updated"
                if (sort !in SORTS) return@get call.problem(HttpStatusCode.BadRequest, "bad_request", "sort must be one of $SORTS")
                val status = p["status"]?.split(',')?.filter { it.isNotBlank() }?.map { Status.parse(it) ?: return@get call.problem(HttpStatusCode.BadRequest, "bad_request", "unknown status $it") }
                val limit = (p["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
                call.respond(store.query(TitleQuery(p["q"], status, p["genre"], p["type"], sort, limit, p["cursor"])))
            }
            get("/facets") { if (call.isAdmin()) call.respond(store.facets()) }
            get("/titles/{id}") {
                if (!call.isAdmin()) return@get
                call.respond(store.get(call.parameters["id"]!!) ?: return@get call.problem(HttpStatusCode.NotFound, "not_found"))
            }
            put("/titles/{id}") {
                if (!call.isAdmin()) return@put
                val t = runCatching { call.receive<Title>() }.getOrNull() ?: return@put call.problem(HttpStatusCode.BadRequest, "bad_request")
                if (t.id != call.parameters["id"]) return@put call.problem(HttpStatusCode.BadRequest, "bad_request", "id in path and body differ")
                call.respond(store.upsert(t, source = "admin")).also { home.clear() }
            }
            post("/titles/{id}/transitions") {
                if (!call.isAdmin()) return@post
                val id = call.parameters["id"]!!
                val req = runCatching { call.receive<TransitionRequest>() }.getOrNull()
                val to = req?.let { Status.parse(it.to) } ?: return@post call.problem(HttpStatusCode.BadRequest, "bad_request", "unknown status")
                if (store.get(id) == null) return@post call.problem(HttpStatusCode.NotFound, "not_found")
                try { call.respond(store.transition(id, to, actor = "admin", reason = req.reason)); home.clear() }
                catch (e: IllegalTransition) { call.problem(HttpStatusCode.Conflict, "illegal_transition", e.message) }
            }
            get("/titles/{id}/history") { if (call.isAdmin()) call.respond(store.history(call.parameters["id"]!!)) }
            get("/rails") { if (call.isAdmin()) call.respond(store.rails()) }
            put("/rails") {
                if (!call.isAdmin()) return@put
                val rails = runCatching { call.receive<List<RailDef>>() }.getOrNull() ?: return@put call.problem(HttpStatusCode.BadRequest, "bad_request")
                val problems = rails.flatMap { r -> r.problems().map { "${r.id}: $it" } } +
                    rails.groupBy { it.id }.filterValues { it.size > 1 }.keys.map { "$it: duplicate id" }
                if (problems.isNotEmpty()) return@put call.problem(HttpStatusCode.BadRequest, "invalid_rail", problems.joinToString("; "))
                store.setRails(rails); home.clear(); call.respond(store.rails())
            }
            post("/rails/preview") {
                if (!call.isAdmin()) return@post
                val def = runCatching { call.receive<RailDef>() }.getOrNull() ?: return@post call.problem(HttpStatusCode.BadRequest, "bad_request")
                def.problems().takeIf { it.isNotEmpty() }?.let { return@post call.problem(HttpStatusCode.BadRequest, "invalid_rail", it.joinToString("; ")) }
                val r = store.resolve(def)
                call.respond(RailPreview(r.matching, r.matchingIsEstimate, r.titles))
            }
        }
    }
}
