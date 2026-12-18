package com.firechannel.catalog

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Rails are definitions with ranking (architecture §6.1b), resolved the same way for every viewer. */
abstract class RailsContract {
    abstract fun store(): CatalogStore

    private fun t(id: String, year: Int, genres: List<String>, type: String = "movie") =
        Title(id, id.uppercase(), "$id.", year, 100, "#112233", Stream("https://cdn.test/$id.mpd", "dash"), null, type, genres)

    private fun seeded(): CatalogStore {
        val s = store()
        listOf(t("alien", 1979, listOf("Sci-Fi", "Horror")), t("blade", 1982, listOf("Sci-Fi")), t("dune", 2021, listOf("Sci-Fi")),
            t("fargo", 1996, listOf("Crime", "Drama"), "series"), t("heat", 1995, listOf("Crime")), t("draft", 2024, listOf("Sci-Fi")))
            .forEach { s.upsert(it, "test") }
        for (id in listOf("alien", "blade", "dune", "fargo", "heat")) for (st in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) s.transition(id, st, "test", null)
        s.replaceMetrics(listOf(MetricRow("blade", 900, 900, 0.8, 0.2), MetricRow("alien", 500, 500, 0.7, 0.6), MetricRow("dune", 50, 50, 0.9, 0.4), MetricRow("heat", 10, 10)))
        return s
    }
    private fun ids(r: Resolved) = r.titles.map { it.title.id }
    private fun sciFi(ranking: String = "trending", pins: List<Pin> = emptyList(), limit: Int = 40) =
        RailDef("sci-fi", "Sci-Fi", "collection", RailRule(genres = listOf("Sci-Fi")), ranking = ranking, pins = pins, limit = limit)

    @Test fun `a collection rail holds published titles matching its rule, trending first`() {
        val r = seeded().resolve(sciFi())
        assertEquals(listOf("blade", "alien", "dune"), ids(r)) // "draft" matches but isn't published
        assertEquals(3, r.matching)
    }

    @Test fun `genres match any of the list, types and years narrow it`() {
        val s = seeded()
        assertEquals(setOf("alien", "fargo", "heat"), ids(s.resolve(RailDef("x", "X", "collection", RailRule(genres = listOf("Horror", "Crime")), ranking = "newest"))).toSet())
        assertEquals(listOf("fargo"), ids(s.resolve(RailDef("x", "X", "collection", RailRule(genres = listOf("Crime"), types = listOf("series")), ranking = "newest"))))
        assertEquals(listOf("blade", "alien"), ids(s.resolve(RailDef("x", "X", "collection", RailRule(genres = listOf("Sci-Fi"), yearFrom = 1970, yearTo = 1989), ranking = "newest"))))
    }

    @Test fun `rankings - newest, most completed (unmeasured last)`() {
        val s = seeded()
        assertEquals(listOf("dune", "blade", "alien"), ids(s.resolve(sciFi("newest"))))
        assertEquals(listOf("alien", "dune", "blade"), ids(s.resolve(sciFi("most_completed"))))
        // Neither is measured: most completed falls back to views, then id.
        assertEquals(listOf("heat", "fargo"), ids(s.resolve(RailDef("c", "C", "collection", RailRule(genres = listOf("Crime")), ranking = "most_completed"))))
    }

    @Test fun `editorial rails keep their order and skip what isn't published`() {
        val r = seeded().resolve(RailDef("picks", "Picks", "editorial", titleIds = listOf("heat", "draft", "alien"), ranking = "editorial"))
        assertEquals(listOf("heat", "alien"), ids(r))
    }

    @Test fun `pins hold titles at fixed positions without duplicating them`() {
        val s = seeded()
        assertEquals(listOf("dune", "blade", "alien"), ids(s.resolve(sciFi(pins = listOf(Pin("dune", 1))))))
        assertEquals(listOf("blade", "alien", "heat", "dune"), ids(s.resolve(sciFi(pins = listOf(Pin("heat", 3))))))
    }

    @Test fun `limit caps what is shown, matching counts everything`() {
        val r = seeded().resolve(sciFi(limit = 2))
        assertEquals(listOf("blade", "alien"), ids(r))
        assertEquals(3, r.matching)
    }

    @Test fun `a title can be in many rails, home leaves out disabled and empty rails`() {
        val s = seeded()
        s.setRails(listOf(sciFi(), RailDef("horror", "Horror", "collection", RailRule(genres = listOf("Horror")), ranking = "trending"),
            RailDef("off", "Off", "collection", RailRule(genres = listOf("Crime")), ranking = "trending", enabled = false),
            RailDef("none", "None", "collection", RailRule(genres = listOf("Western")), ranking = "trending")))
        val home = s.home()
        assertEquals(listOf("sci-fi", "horror"), home.rails.map { it.id })
        assertTrue(home.rails.all { r -> r.titles.any { it.id == "alien" } })
    }
}

class MemoryRailsTest : RailsContract() { override fun store() = MemoryStore() }
class PostgresRailsTest : RailsContract() {
    private val opened = mutableListOf<PostgresStore>()
    @kotlin.test.AfterTest fun closeStores() { opened.forEach { it.close() }; opened.clear() }
    private var n = 0
    override fun store(): CatalogStore {
        val db = "r${System.nanoTime()}${n++}"
        val pg = PostgresStoreTest.pg
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, poolSize = 2).also { opened += it }
    }
}

class RailsApiTest {
    @Test fun `invalid definitions are rejected with the reason`() = testApplication {
        app()
        val res = admin(HttpMethod.Put, "/admin/v1/rails", """[{"id":"x","name":"X","kind":"collection","ranking":"editorial","rule":{"genres":["Drama"]}}]""")
        assertEquals(HttpStatusCode.BadRequest, res.status)
        assertTrue(res.bodyAsText().contains("editorial ranking"))
        assertEquals(HttpStatusCode.BadRequest, admin(HttpMethod.Put, "/admin/v1/rails", """[{"id":"x","name":"X","kind":"collection","ranking":"trending"}]""").status)
    }

    @Test fun `preview resolves an unsaved definition`() = testApplication {
        val store = app()
        store.upsert(SAMPLE, "test"); for (s in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) store.transition("sintel", s, "t", null)
        val res = admin(HttpMethod.Post, "/admin/v1/rails/preview", """{"id":"p","name":"P","kind":"editorial","titleIds":["sintel","nope"],"ranking":"editorial"}""")
        val body = json(res.bodyAsText()).jsonObject
        assertEquals(1, body["matching"]!!.jsonPrimitive.int)
        assertEquals("sintel", body["titles"]!!.jsonArray.single().jsonObject["title"]!!.jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test fun `the home screen is cached, but a takedown leaves it at once`() = testApplication {
        val store = app()
        store.upsert(SAMPLE, "test"); for (s in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) store.transition("sintel", s, "t", null)
        admin(HttpMethod.Put, "/admin/v1/rails", """[{"id":"p","name":"P","kind":"editorial","titleIds":["sintel"],"ranking":"editorial"}]""")
        assertTrue(client.get("/v1/home").bodyAsText().contains("sintel"))
        admin(HttpMethod.Post, "/admin/v1/titles/sintel/transitions", """{"to":"taken_down","reason":"claim"}""")
        assertFalse(client.get("/v1/home").bodyAsText().contains("sintel"))
    }
}

class RailsWireTest {
    @Test fun `rail definitions come back complete, defaults included`() = testApplication {
        app()
        admin(HttpMethod.Put, "/admin/v1/rails", """[{"id":"p","name":"P","titleIds":["x"]}]""")
        val r = json(admin(HttpMethod.Get, "/admin/v1/rails").bodyAsText()).jsonArray.single().jsonObject
        assertEquals("editorial", r["kind"]!!.jsonPrimitive.content)
        assertEquals("editorial", r["ranking"]!!.jsonPrimitive.content)
        assertEquals(true, r["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(40, r["limit"]!!.jsonPrimitive.int)
    }
}
