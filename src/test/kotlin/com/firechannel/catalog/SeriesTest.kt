package com.firechannel.catalog

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A clock tests can move forward, so a scheduled release can be watched happening. */
class TestClock(var now: Instant = Instant.parse("2026-12-17T12:00:00Z")) : Clock() {
    override fun instant() = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    fun advance(d: Duration) { now = now.plus(d) }
}

val PUBLISH = listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)
fun CatalogStore.publish(t: Title) { upsert(t, "test"); PUBLISH.forEach { transition(t.id, it, "test", null) } }

fun series(id: String, year: Int = 2024, genres: List<String> = listOf("Crime")) =
    Title(id, id.uppercase(), "$id.", year, 2700, "#112233", null, null, "series", genres)
fun episode(series: String, season: Int, n: Int, year: Int = 2024, availableFrom: Instant? = null) =
    Title("$series-s${season}e$n", "Episode $n", "Episode $n.", year, 2700, "#112233", Stream("https://cdn.test/$series/$season/$n.mpd", "dash"), null, "episode",
        seriesId = series, season = season, episode = n, availableFrom = availableFrom?.toString())
fun movie(id: String, year: Int, genres: List<String> = listOf("Crime"), availableUntil: Instant? = null) =
    Title(id, id.uppercase(), "$id.", year, 6000, "#112233", Stream("https://cdn.test/$id.mpd", "dash"), null, "movie", genres, availableUntil = availableUntil?.toString())

/** Series and episodes (architecture §6.1c): the same behaviour from both stores. */
abstract class SeriesContract {
    abstract fun store(clock: Clock): CatalogStore
    val clock = TestClock()
    private val release get() = clock.now.plus(Duration.ofDays(1))

    /** fargo: S1E1, S1E2 and S2E1 released; S1E3 scheduled for tomorrow. heat: a movie from earlier this year. */
    fun seeded(): CatalogStore {
        val s = store(clock)
        s.publish(movie("heat", 2026))
        clock.advance(Duration.ofMinutes(1))
        s.publish(series("fargo"))
        s.publish(episode("fargo", 1, 1)); s.publish(episode("fargo", 1, 2)); s.publish(episode("fargo", 2, 1))
        s.publish(episode("fargo", 1, 3, year = 2026, availableFrom = release))
        return s
    }
    private fun ids(ts: List<Title>?) = ts?.map { it.id }

    @Test fun `an episode needs a series that exists`() {
        val s = seeded()
        assertFailsWith<InvalidTitle> { s.upsert(episode("nope", 1, 1), "test") }
        assertFailsWith<InvalidTitle> { s.upsert(episode("heat", 1, 1), "test") }
    }

    @Test fun `season and episode number are unique within a series`() {
        val s = seeded()
        assertFailsWith<DuplicateEpisode> { s.upsert(episode("fargo", 1, 2).copy(id = "fargo-again"), "test") }
        s.upsert(episode("fargo", 1, 2).copy(name = "Renamed"), "test") // the same episode can be updated
    }

    @Test fun `a scheduled episode stays hidden until its release, then appears with no write`() {
        val s = seeded()
        val release = release
        assertEquals(listOf("fargo-s1e1", "fargo-s1e2"), ids(s.season("fargo", 1)?.episodes))
        assertNull(s.live("fargo-s1e3"))
        val before = s.seriesPage("fargo")!!
        assertEquals(listOf(SeasonInfo(1, 2), SeasonInfo(2, 1)), before.seasons)
        assertEquals(release.toString(), before.series.series!!.nextReleaseAt)
        assertEquals(3, before.series.series!!.episodeCount)
        assertEquals(release, s.nextBoundary())

        clock.advance(Duration.ofDays(1).plusSeconds(1)); s.refreshReleases()
        assertEquals(listOf("fargo-s1e1", "fargo-s1e2", "fargo-s1e3"), ids(s.season("fargo", 1)?.episodes))
        assertNotNull(s.live("fargo-s1e3"))
        val after = s.seriesPage("fargo")!!.series.series!!
        assertEquals(4, after.episodeCount)
        assertNull(after.nextReleaseAt)
        assertEquals(release.toString(), after.lastReleasedAt)
        assertTrue(after.airing)
    }

    @Test fun `episodes inherit the series genres unless they set their own`() {
        assertEquals(listOf("Crime"), seeded().season("fargo", 1)!!.episodes.first().genres)
    }

    @Test fun `rails show the series, never its episodes`() {
        val s = seeded()
        val crime = s.resolve(RailDef("c", "Crime", "collection", RailRule(genres = listOf("Crime")), ranking = "trending"))
        assertEquals(setOf("fargo", "heat"), crime.titles.map { it.title.id }.toSet())
        val picks = s.resolve(RailDef("p", "Picks", "editorial", titleIds = listOf("fargo-s1e1", "heat"), ranking = "editorial"))
        assertEquals(listOf("heat"), picks.titles.map { it.title.id })
    }

    @Test fun `a series with no released episodes isn't shown`() {
        val s = seeded()
        s.publish(series("soon")); s.publish(episode("soon", 1, 1, availableFrom = release))
        val all = s.resolve(RailDef("c", "Crime", "collection", RailRule(genres = listOf("Crime")), ranking = "trending")).titles.map { it.title.id }
        assertFalse("soon" in all)
        assertNull(s.seriesPage("soon"))
        assertEquals(release, s.nextBoundary())
    }

    @Test fun `an episode is live only while its series is`() {
        val s = seeded()
        s.transition("fargo", Status.TAKEN_DOWN, "legal", "claim")
        assertNull(s.live("fargo-s1e1"))
        assertNull(s.season("fargo", 1))
        assertNull(s.seriesPage("fargo"))
    }

    @Test fun `trending for a series is its episodes' views`() {
        val s = seeded()
        s.replaceMetrics(listOf(MetricRow("heat", 100, 100), MetricRow("fargo-s1e1", 80, 80), MetricRow("fargo-s1e2", 60, 60)))
        val r = s.resolve(RailDef("c", "Crime", "collection", RailRule(genres = listOf("Crime")), ranking = "trending"))
        assertEquals(listOf("fargo", "heat"), r.titles.map { it.title.id })
        assertEquals(140, r.titles.first().metrics!!.views30d)
    }

    @Test fun `newest - a show with a new episode moves ahead of an older title`() {
        val s = seeded()
        val newest = RailDef("n", "New", "collection", RailRule(genres = listOf("Crime")), ranking = "newest")
        assertEquals(listOf("heat", "fargo"), s.resolve(newest).titles.map { it.title.id }) // fargo's released episodes are from 2024
        clock.advance(Duration.ofDays(2)); s.refreshReleases()
        assertEquals(listOf("fargo", "heat"), s.resolve(newest).titles.map { it.title.id }) // a 2026 episode, released after heat
    }

    @Test fun `a period rail (to-year set) ranks newest by each title's own year`() {
        val s = seeded()
        s.publish(movie("drive", 2023)); s.publish(movie("knives", 2025))
        val period = RailDef("p", "Early 20s", "collection", RailRule(genres = listOf("Crime"), yearFrom = 2020, yearTo = 2025), ranking = "newest")
        clock.advance(Duration.ofDays(2)); s.refreshReleases() // fargo now has a 2026 episode out
        assertEquals(listOf("knives", "fargo", "drive"), s.resolve(period).titles.map { it.title.id })
    }

    @Test fun `availableUntil ends a title's window`() {
        val s = seeded()
        s.publish(movie("leaving", 2020, availableUntil = release))
        assertNotNull(s.live("leaving"))
        clock.advance(Duration.ofDays(2)); s.refreshReleases()
        assertNull(s.live("leaving"))
    }

    @Test fun `admin sees every episode of a series in order, scheduled ones flagged`() {
        val s = seeded()
        val eps = s.query(TitleQuery(seriesId = "fargo", sort = "episode")).items
        assertEquals(listOf("fargo-s1e1", "fargo-s1e2", "fargo-s1e3", "fargo-s2e1"), eps.map { it.title.id })
        assertEquals(listOf(false, false, true, false), eps.map { it.scheduled })
        assertEquals(setOf("heat", "fargo"), s.query(TitleQuery(types = listOf("movie", "series"))).items.map { it.title.id }.toSet())
    }

    @Test fun `admin seasons count every episode by release state, and a season can be listed alone`() {
        val s = seeded()
        s.upsert(episode("fargo", 2, 2), "test") // received, not published
        assertEquals(listOf(AdminSeason(1, 3, 2, 1), AdminSeason(2, 2, 1, 0)), s.seasons("fargo"))
        assertEquals(listOf("fargo-s2e1", "fargo-s2e2"), s.query(TitleQuery(seriesId = "fargo", season = 2, sort = "episode")).items.map { it.title.id })
        assertEquals(emptyList(), s.seasons("heat"))
    }
}

class MemorySeriesTest : SeriesContract() { override fun store(clock: Clock) = MemoryStore(clock) }
class PostgresSeriesTest : SeriesContract() {
    private val opened = mutableListOf<PostgresStore>()
    @kotlin.test.AfterTest fun closeStores() { opened.forEach { it.close() }; opened.clear() }
    override fun store(clock: Clock): CatalogStore {
        val db = "s${System.nanoTime()}"
        val pg = PostgresStoreTest.pg
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, poolSize = 2, clock = clock).also { opened += it }
    }
}

/** Release state stored in Postgres must catch up even when only the admin is reading (no viewer traffic). */
class PostgresSeriesApiTest {
    @Test fun `the admin sees a release that has passed without any viewer request`() = testApplication {
        val clock = TestClock()
        val db = "a${System.nanoTime()}"
        val pg = PostgresStoreTest.pg
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        val store = PostgresStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, poolSize = 2, clock = clock)
        try {
            application { module(store, adminToken = ADMIN, clock = clock) }
            val first = clock.now.plus(Duration.ofMinutes(10)); val second = clock.now.plus(Duration.ofMinutes(20))
            store.publish(series("fargo")); store.publish(episode("fargo", 1, 1))
            store.publish(episode("fargo", 1, 2, availableFrom = first)); store.publish(episode("fargo", 1, 3, availableFrom = second))
            clock.advance(Duration.ofMinutes(15)) // the first scheduled episode is out; nobody has watched
            val summary = json(admin(HttpMethod.Get, "/admin/v1/titles/fargo").bodyAsText()).jsonObject["title"]!!.jsonObject["series"]!!.jsonObject
            assertEquals(second.toString(), summary["nextReleaseAt"]!!.jsonPrimitive.content)
            assertEquals(2, summary["episodeCount"]!!.jsonPrimitive.int)
        } finally { store.close() }
    }
}

class SeriesApiTest {
    private val clock = TestClock()
    private val release get() = clock.now.plus(Duration.ofSeconds(10))
    private fun ApplicationTestBuilder.seriesApp(): CatalogStore {
        val store = MemoryStore(clock)
        application { module(store, adminToken = ADMIN, clock = clock) }
        store.publish(series("fargo")); store.publish(episode("fargo", 1, 1)); store.publish(episode("fargo", 1, 2, availableFrom = release))
        store.setRails(listOf(RailDef("crime", "Crime", "collection", RailRule(genres = listOf("Crime")), ranking = "newest")))
        return store
    }

    @Test fun `series page and season`() = testApplication {
        seriesApp()
        val page = json(client.get("/v1/series/fargo").bodyAsText()).jsonObject
        assertEquals(1, page["seasons"]!!.jsonArray.single().jsonObject["episodeCount"]!!.jsonPrimitive.int)
        assertEquals(release.toString(), page["series"]!!.jsonObject["series"]!!.jsonObject["nextReleaseAt"]!!.jsonPrimitive.content)
        val season = json(client.get("/v1/series/fargo/seasons/1").bodyAsText()).jsonObject
        assertEquals(listOf("fargo-s1e1"), season["episodes"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/titles/fargo-s1e2").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/series/fargo/seasons/9").status)
    }

    @Test fun `caches never run past the next release, and the release shows up on time`() = testApplication {
        seriesApp()
        val home = client.get("/v1/home")
        val maxAge = home.headers[HttpHeaders.CacheControl]!!.substringAfter("max-age=").toInt()
        assertTrue(maxAge in 1..10, "max-age $maxAge must not pass the release in 10 s")
        assertFalse(client.get("/v1/series/fargo/seasons/1").bodyAsText().contains("fargo-s1e2"))
        clock.advance(Duration.ofSeconds(11))
        assertTrue(client.get("/v1/series/fargo/seasons/1").bodyAsText().contains("fargo-s1e2"))
        assertEquals(HttpStatusCode.OK, client.get("/v1/titles/fargo-s1e2").status)
        assertEquals("max-age=30", client.get("/v1/home").headers[HttpHeaders.CacheControl])
    }

    @Test fun `a release scheduled through another instance is picked up within 30 s`() = testApplication {
        val store = seriesApp()
        clock.advance(Duration.ofSeconds(11)); client.get("/v1/home") // fargo-s1e2 released; nothing else scheduled
        assertEquals("max-age=30", client.get("/v1/home").headers[HttpHeaders.CacheControl])
        val at = clock.now.plus(Duration.ofSeconds(40))
        store.publish(episode("fargo", 1, 3, availableFrom = at)) // straight to the store, as another instance would
        clock.advance(Duration.ofSeconds(31))
        val maxAge = client.get("/v1/home").headers[HttpHeaders.CacheControl]!!.substringAfter("max-age=").toInt()
        assertTrue(maxAge <= 9, "max-age $maxAge must not pass the release")
    }

    @Test fun `admin seasons endpoint`() = testApplication {
        seriesApp()
        val seasons = json(admin(HttpMethod.Get, "/admin/v1/series/fargo/seasons").bodyAsText()).jsonArray.single().jsonObject
        assertEquals(2, seasons["episodes"]!!.jsonPrimitive.int); assertEquals(1, seasons["scheduled"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.NotFound, admin(HttpMethod.Get, "/admin/v1/series/nope/seasons").status)
        val rec = json(admin(HttpMethod.Get, "/admin/v1/titles/fargo").bodyAsText()).jsonObject
        assertEquals(release.toString(), rec["title"]!!.jsonObject["series"]!!.jsonObject["nextReleaseAt"]!!.jsonPrimitive.content)
        val page = json(admin(HttpMethod.Get, "/admin/v1/titles?seriesId=fargo&season=1&sort=episode").bodyAsText()).jsonObject
        assertEquals(listOf(false, true), page["items"]!!.jsonArray.map { it.jsonObject["scheduled"]!!.jsonPrimitive.boolean })
    }

    @Test fun `episode validation - unknown series is 400, a taken season and number is 409, a movie needs a stream`() = testApplication {
        seriesApp()
        assertEquals(HttpStatusCode.BadRequest, admin(HttpMethod.Put, "/admin/v1/titles/x-s1e1",
            """{"id":"x-s1e1","name":"x","synopsis":"x","year":2024,"durationSec":60,"accent":"#112233","type":"episode","seriesId":"nope","season":1,"episode":1,"stream":{"url":"https://c/x.mpd","format":"dash"}}""").status)
        assertEquals(HttpStatusCode.Conflict, admin(HttpMethod.Put, "/admin/v1/titles/dup",
            """{"id":"dup","name":"x","synopsis":"x","year":2024,"durationSec":60,"accent":"#112233","type":"episode","seriesId":"fargo","season":1,"episode":1,"stream":{"url":"https://c/x.mpd","format":"dash"}}""").status)
        assertEquals(HttpStatusCode.BadRequest, admin(HttpMethod.Put, "/admin/v1/titles/m",
            """{"id":"m","name":"x","synopsis":"x","year":2024,"durationSec":60,"accent":"#112233","type":"movie"}""").status)
        assertEquals(HttpStatusCode.BadRequest, admin(HttpMethod.Put, "/admin/v1/titles/e",
            """{"id":"e","name":"x","synopsis":"x","year":2024,"durationSec":60,"accent":"#112233","type":"episode","seriesId":"fargo","stream":{"url":"https://c/x.mpd","format":"dash"}}""").status)
    }
}
