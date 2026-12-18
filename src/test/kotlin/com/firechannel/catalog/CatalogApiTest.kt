package com.firechannel.catalog

import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

const val ADMIN = "test-admin-token-0123456789abcdef"

val SAMPLE = Title("sintel", "Sintel", "A girl and a dragon.", 2010, 888, "#8c3b2b",
    Stream("https://cdn.test/sintel.mpd", "dash"), Artwork("artwork/sintel/thumb.jpg", "artwork/sintel/backdrop.jpg", "CC BY"))
val OTHER = SAMPLE.copy(id = "bbb", name = "Big Buck Bunny", stream = Stream("https://cdn.test/bbb.m3u8", "hls"), artwork = null)

fun ApplicationTestBuilder.app(store: CatalogStore = MemoryStore()): CatalogStore {
    application { module(store, adminToken = ADMIN) }
    return store
}

suspend fun ApplicationTestBuilder.admin(method: HttpMethod, path: String, body: String? = null) = client.request(path) {
    this.method = method; bearerAuth(ADMIN)
    body?.let { contentType(ContentType.Application.Json); setBody(it) }
}

fun json(s: String) = Json.parseToJsonElement(s)

class CatalogApiTest {
    private fun publish(store: CatalogStore, t: Title, rail: String = "open-movies") {
        store.upsert(t, source = "test")
        for (s in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) store.transition(t.id, s, "test", null)
        store.setRails(listOf(RailDef(rail, "Open Movies", titleIds = (store.rails().firstOrNull { it.id == rail }?.titleIds ?: emptyList()) + t.id)))
    }

    @Test fun `home lists only published titles, rails in order`() = testApplication {
        val store = app()
        publish(store, SAMPLE)
        store.upsert(OTHER, source = "test") // received, not published
        store.setRails(listOf(RailDef("open-movies", "Open Movies", titleIds = listOf("sintel", "bbb"))))
        val home = json(client.get("/v1/home").bodyAsText()).jsonObject
        val titles = home["rails"]!!.jsonArray.single().jsonObject["titles"]!!.jsonArray
        assertEquals(listOf("sintel"), titles.map { it.jsonObject["id"]!!.jsonPrimitive.content })
    }

    @Test fun `rails with nothing published are left out`() = testApplication {
        val store = app()
        store.upsert(OTHER, source = "test")
        store.setRails(listOf(RailDef("empty", "Empty", titleIds = listOf("bbb"))))
        assertEquals(0, json(client.get("/v1/home").bodyAsText()).jsonObject["rails"]!!.jsonArray.size)
    }

    @Test fun `home satisfies the fc-contracts catalog schema`() = testApplication {
        val store = app()
        publish(store, SAMPLE); publish(store, OTHER)
        val spec = Path.of("../fc-contracts/openapi/catalog.yaml")
        val mapper = com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
        val tree = mapper.readTree(spec.readText())
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(java.net.URI("https://fc/catalog.yaml#/components/schemas/Home"), tree, com.networknt.schema.SchemaValidatorsConfig.builder().build())
        val errors = schema.validate(com.fasterxml.jackson.databind.ObjectMapper().readTree(client.get("/v1/home").bodyAsText()))
        assertTrue(errors.isEmpty(), errors.joinToString())
    }

    @Test fun `a single title is served only while published`() = testApplication {
        val store = app()
        store.upsert(OTHER, source = "test")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/titles/bbb").status)
        publish(store, OTHER)
        assertEquals(HttpStatusCode.OK, client.get("/v1/titles/bbb").status)
        store.transition("bbb", Status.TAKEN_DOWN, "rights", "copyright claim")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/titles/bbb").status)
    }

    @Test fun `admin API needs the admin token`() = testApplication {
        app()
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/v1/titles").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/v1/titles") { bearerAuth("wrong") }.status)
    }

    @Test fun `admin creates a title as received, and transitions it through the workflow with history`() = testApplication {
        app()
        val put = admin(HttpMethod.Put, "/admin/v1/titles/bbb", Json.encodeToString(Title.serializer(), OTHER))
        assertEquals(HttpStatusCode.OK, put.status)
        assertEquals("received", json(put.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content)
        for (to in listOf("processing", "in_review", "approved", "published"))
            assertEquals(HttpStatusCode.OK, admin(HttpMethod.Post, "/admin/v1/titles/bbb/transitions", """{"to":"$to","reason":"ok"}""").status, to)
        val history = json(admin(HttpMethod.Get, "/admin/v1/titles/bbb/history").bodyAsText()).jsonArray
        assertEquals(listOf("received", "processing", "in_review", "approved", "published"), history.map { it.jsonObject["to"]!!.jsonPrimitive.content })
        assertTrue(history.all { it.jsonObject["actor"]!!.jsonPrimitive.content == "admin" })
    }

    @Test fun `an illegal transition is a 409 and changes nothing`() = testApplication {
        app()
        admin(HttpMethod.Put, "/admin/v1/titles/bbb", Json.encodeToString(Title.serializer(), OTHER))
        val res = admin(HttpMethod.Post, "/admin/v1/titles/bbb/transitions", """{"to":"published"}""")
        assertEquals(HttpStatusCode.Conflict, res.status)
        assertEquals("received", json(admin(HttpMethod.Get, "/admin/v1/titles/bbb").bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test fun `admin sets the rails, in order`() = testApplication {
        val store = app()
        publish(store, SAMPLE); publish(store, OTHER)
        val res = admin(HttpMethod.Put, "/admin/v1/rails", """[{"id":"picks","name":"Picks","titleIds":["bbb","sintel"]}]""")
        assertEquals(HttpStatusCode.OK, res.status)
        val ids = json(client.get("/v1/home").bodyAsText()).jsonObject["rails"]!!.jsonArray.single().jsonObject["titles"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("bbb", "sintel"), ids)
    }

    @Test fun `the seed loads a catalog document as published titles, once`() {
        val store = MemoryStore()
        val doc = """{"rails":[{"id":"open-movies","name":"Open Movies","titles":[${Json.encodeToString(Title.serializer(), SAMPLE)}]}]}"""
        assertEquals(1, Seed.load(store, doc))
        assertEquals(0, Seed.load(store, doc))
        assertEquals(Status.PUBLISHED, store.get("sintel")!!.status)
        assertEquals("seed", store.get("sintel")!!.source)
    }
}
