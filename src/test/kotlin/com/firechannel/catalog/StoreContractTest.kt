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
        s.setRails(listOf(Rail("b", "B", listOf("2", "1")), Rail("a", "A", listOf("3"))))
        assertEquals(listOf("b", "a"), s.rails().map { it.id })
        assertEquals(listOf("2", "1"), s.rails().first().titleIds)
        s.setRails(listOf(Rail("a", "A", emptyList())))
        assertEquals(listOf("a"), s.rails().map { it.id })
    }
}

class MemoryStoreTest : StoreContract() { override fun store() = MemoryStore() }

/** Integration: real Postgres in Docker (Testcontainers), migrations applied by connect(). */
class PostgresStoreTest : StoreContract() {
    companion object {
        val pg = PostgreSQLContainer("postgres:17-alpine").also { it.start() }
        private var n = 0
    }
    override fun store(): CatalogStore {
        // A fresh database per test, so tests don't see each other's rows.
        val db = "t${n++}"
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password)
    }
}
