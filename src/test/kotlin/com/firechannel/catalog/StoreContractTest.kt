package com.firechannel.catalog

import org.testcontainers.containers.PostgreSQLContainer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The same behaviour from both stores, so the in-memory store the API tests use can't drift from Postgres. */
abstract class StoreContract {
    abstract fun store(): CatalogStore

    @Test fun `a new title is received, and an update keeps its status`() {
        val s = store()
        assertEquals(Status.RECEIVED, s.upsert(SAMPLE, "test").status)
        s.transition("sintel", Status.PROCESSING, "worker", null)
        assertEquals(Status.PROCESSING, s.upsert(SAMPLE.copy(name = "Sintel (2010)"), "test").status)
        assertEquals("Sintel (2010)", s.get("sintel")!!.title.name)
    }

    @Test fun `transitions follow the workflow and are recorded with actor and reason`() {
        val s = store()
        s.upsert(SAMPLE, "test")
        assertFailsWith<IllegalTransition> { s.transition("sintel", Status.PUBLISHED, "admin", null) }
        s.transition("sintel", Status.PROCESSING, "worker", "ingest started")
        val h = s.history("sintel")
        assertEquals(listOf(null, Status.RECEIVED), h.map { it.from })
        assertEquals("worker", h.last().actor)
        assertEquals("ingest started", h.last().reason)
    }

    @Test fun `metadata round-trips, including DRM and artwork`() {
        val s = store()
        val t = SAMPLE.copy(stream = Stream("https://cdn.test/x.mpd", "dash", Drm("widevine", "https://lic.test/v1/license/widevine")))
        s.upsert(t, "test")
        assertEquals(t, s.get("sintel")!!.title)
        assertNull(s.get("nope"))
    }

    @Test fun `rails keep their order and their titles' order`() {
        val s = store()
        s.setRails(listOf(RailDef("b", "B", titleIds = listOf("2", "1")), RailDef("a", "A", titleIds = listOf("3"))))
        assertEquals(listOf("b", "a"), s.rails().map { it.id })
        assertEquals(listOf("2", "1"), s.rails().first().titleIds)
        s.setRails(listOf(RailDef("a", "A")))
        assertEquals(listOf("a"), s.rails().map { it.id })
    }
}

class MemoryStoreTest : StoreContract() { override fun store() = MemoryStore() }

/** Integration: real Postgres in Docker (Testcontainers), migrations applied by connect(). */
class PostgresStoreTest : StoreContract() {
    private val opened = mutableListOf<PostgresStore>()
    @kotlin.test.AfterTest fun closeStores() { opened.forEach { it.close() }; opened.clear() }
    companion object {
        val pg = PostgreSQLContainer("postgres:17-alpine").also { it.start() }
        private var n = 0
    }
    override fun store(): CatalogStore {
        // A fresh database per test, so tests don't see each other's rows.
        val db = "t${n++}"
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, poolSize = 2).also { opened += it }
    }
}

/** Catalog at scale (architecture §6.1a): server-side query, keyset paging, metrics read model, facets. */
abstract class QueryContract {
    abstract fun store(): CatalogStore

    private fun t(id: String, name: String, year: Int = 2010, genres: List<String> = emptyList(), type: String = "movie", duration: Int = 100) =
        Title(id, name, "$name.", year, duration, "#112233", Stream("https://cdn.test/$id.mpd", "dash"), null, type, genres)

    private fun seeded(): CatalogStore {
        val s = store()
        listOf(
            t("a", "Alien", 1979, listOf("Sci-Fi", "Horror")), t("b", "Blade Runner", 1982, listOf("Sci-Fi")),
            t("c", "Casablanca", 1942, listOf("Drama", "Romance")), t("d", "Dune", 2021, listOf("Sci-Fi"), "movie", 200),
            t("e", "Easy Rider", 1969, listOf("Drama")), t("f", "Fargo", 1996, listOf("Crime", "Drama"), "series"),
        ).forEach { s.upsert(it, "test") }
        for (id in listOf("a", "b", "c", "d", "f")) for (st in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) s.transition(id, st, "test", null)
        return s
    }

    @Test fun `search is a case-insensitive substring of the name`() {
        assertEquals(listOf("b"), seeded().query(TitleQuery(q = "blade")).items.map { it.title.id })
        assertEquals(setOf("a", "c", "f"), seeded().query(TitleQuery(q = "A", sort = "name")).items.map { it.title.id }.filter { it in setOf("a", "c", "f") }.toSet())
    }

    @Test fun `filters by status, genre and type, together`() {
        val s = seeded()
        assertEquals(listOf("e"), s.query(TitleQuery(status = listOf(Status.RECEIVED))).items.map { it.title.id })
        assertEquals(listOf("a", "b", "d"), s.query(TitleQuery(genre = "Sci-Fi", sort = "name")).items.map { it.title.id })
        assertEquals(listOf("f"), s.query(TitleQuery(genre = "Drama", types = listOf("series"))).items.map { it.title.id })
        assertEquals(listOf("c", "f"), s.query(TitleQuery(genre = "Drama", status = listOf(Status.PUBLISHED), sort = "name")).items.map { it.title.id })
    }

    @Test fun `keyset pages cover every match exactly once, in order`() {
        val s = seeded()
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = s.query(TitleQuery(sort = "name", limit = 2, cursor = cursor))
            seen += page.items.map { it.title.id }
            cursor = page.nextCursor
        } while (cursor != null)
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), seen)
    }

    @Test fun `sorts by year, and by views from the metrics read model, with ties broken by id`() {
        val s = seeded()
        assertEquals(listOf("d", "f", "b", "a", "e", "c"), s.query(TitleQuery(sort = "year")).items.map { it.title.id })
        s.replaceMetrics(listOf(MetricRow("b", 50, 40, 0.9, 0.5, 60.0, 0.05), MetricRow("d", 50, 40, 0.8, 0.4, 100.0, 0.0), MetricRow("a", 7, 7)))
        val byViews = s.query(TitleQuery(sort = "views30d", limit = 3))
        assertEquals(listOf("b", "d", "a"), byViews.items.map { it.title.id })
        assertEquals(50, byViews.items[1].metrics!!.views30d)
        val next = s.query(TitleQuery(sort = "views30d", limit = 3, cursor = byViews.nextCursor)).items.map { it.title.id }
        assertEquals(listOf("c", "e", "f"), next) // no views: still listed, ordered by id
    }

    @Test fun `average viewed is watched seconds over the runtime the catalog holds`() {
        val s = seeded()
        s.replaceMetrics(listOf(MetricRow("d", 10, 10, 0.5, 0.2, 50.0, 0.1)))
        val d = s.query(TitleQuery(q = "dune")).items.single().metrics!!
        assertEquals(0.25, d.avgViewed) // 50 s of 200 s
        assertEquals(0.1, d.problemRate)
    }

    @Test fun `a metrics refresh replaces the previous one, so titles drop to zero when their views age out`() {
        val s = seeded()
        s.replaceMetrics(listOf(MetricRow("a", 9, 9)))
        s.replaceMetrics(listOf(MetricRow("b", 3, 3)))
        assertNull(s.query(TitleQuery(q = "alien")).items.single().metrics)
        assertEquals(3, s.query(TitleQuery(q = "blade")).items.single().metrics!!.views30d)
    }

    @Test fun `totals are exact below the cap and flagged as estimates above it`() {
        val s = seeded()
        val page = s.query(TitleQuery(limit = 2))
        assertEquals(6, page.total); assertEquals(false, page.totalIsEstimate)
        val capped = s.query(TitleQuery(limit = 2), countCap = 4)
        assertEquals(4, capped.total); assertEquals(true, capped.totalIsEstimate)
    }

    @Test fun `facets count statuses and genres`() {
        val f = seeded().facets()
        assertEquals(6, f.total)
        assertEquals(5, f.status["published"]); assertEquals(1, f.status["received"])
        assertEquals(3, f.genres["Sci-Fi"]); assertEquals(3, f.genres["Drama"])
    }
}

class MemoryQueryTest : QueryContract() { override fun store() = MemoryStore() }
class PostgresQueryTest : QueryContract() {
    private val opened = mutableListOf<PostgresStore>()
    @kotlin.test.AfterTest fun closeStores() { opened.forEach { it.close() }; opened.clear() }
    private var n = 0
    override fun store(): CatalogStore {
        val db = "q${System.nanoTime()}${n++}"
        val pg = PostgresStoreTest.pg
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, poolSize = 2).also { opened += it }
    }
}
