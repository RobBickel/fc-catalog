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
fun Application.module(store: CatalogStore, adminToken: String, assetsDir: File? = null) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }) }

    suspend fun ApplicationCall.isAdmin(): Boolean {
        val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim()
        if (token != null && constantTimeEquals(token, adminToken)) return true
        problem(HttpStatusCode.Unauthorized, "unauthenticated"); return false
    }

    routing {
        get("/health") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }

        get("/v1/home") { call.respond(store.home()) }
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
                call.respond(store.upsert(t, source = "admin"))
            }
            post("/titles/{id}/transitions") {
                if (!call.isAdmin()) return@post
                val id = call.parameters["id"]!!
                val req = runCatching { call.receive<TransitionRequest>() }.getOrNull()
                val to = req?.let { Status.parse(it.to) } ?: return@post call.problem(HttpStatusCode.BadRequest, "bad_request", "unknown status")
                if (store.get(id) == null) return@post call.problem(HttpStatusCode.NotFound, "not_found")
                try { call.respond(store.transition(id, to, actor = "admin", reason = req.reason)) }
                catch (e: IllegalTransition) { call.problem(HttpStatusCode.Conflict, "illegal_transition", e.message) }
            }
            get("/titles/{id}/history") { if (call.isAdmin()) call.respond(store.history(call.parameters["id"]!!)) }
            get("/rails") { if (call.isAdmin()) call.respond(store.rails()) }
            put("/rails") {
                if (!call.isAdmin()) return@put
                val rails = runCatching { call.receive<List<Rail>>() }.getOrNull() ?: return@put call.problem(HttpStatusCode.BadRequest, "bad_request")
                store.setRails(rails); call.respond(store.rails())
            }
        }
    }
}
