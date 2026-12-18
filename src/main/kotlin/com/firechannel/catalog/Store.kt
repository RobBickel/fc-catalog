package com.firechannel.catalog

import java.time.Clock
import java.time.Instant

class IllegalTransition(val from: Status, val to: Status) : RuntimeException("cannot go from ${from.wire} to ${to.wire}")

/** Catalog persistence. Postgres in production (PostgresStore); MemoryStore for fast API tests. */
interface CatalogStore {
    /**
     * Creates a title as `received`, or updates its metadata keeping its status. Throws InvalidTitle if an episode's
     * series doesn't exist or isn't a series, DuplicateEpisode if its season and number are taken.
     */
    fun upsert(title: Title, source: String): TitleRecord
    fun get(id: String): TitleRecord?
    fun all(): List<TitleRecord>
    /** Applies a workflow transition and records it; throws IllegalTransition if the workflow forbids it. */
    fun transition(id: String, to: Status, actor: String, reason: String?): TitleRecord
    fun history(id: String): List<Transition>
    fun rails(): List<RailDef>
    fun setRails(rails: List<RailDef>)
    /** Resolves a rail definition: published titles only, ranked, pinned, limited. */
    fun resolve(def: RailDef, countCap: Int = 10_000, count: Boolean = true): Resolved

    /** Server-side search/filter/sort with keyset paging. Totals are exact up to countCap, then flagged as estimates. */
    fun query(q: TitleQuery, countCap: Int = 10_000): TitlePage
    fun facets(): Facets
    /** Replaces the metrics read model with a fresh rollup from fc-qoe-ingest (titles absent from it have no views). */
    fun replaceMetrics(rows: List<MetricRow>)

    // Read API (architecture §6.1c). Live = published, inside its window, and for an episode, its series too; a series
    // is live only once it has a released episode. Rails never contain episodes.
    /** A live title, with its series summary if it's a series. */
    fun live(id: String): Title?
    fun seriesPage(id: String): SeriesPage?
    /** A live series' released episodes in one season, in order; null if there are none. */
    fun season(seriesId: String, season: Int): Season?
    /** The next time a window opens or closes (a scheduled release or a licence end), if any. */
    fun nextBoundary(): Instant?
    /** Admin: every season of a series with counts by release state; empty if it has no episodes or isn't a series. */
    fun seasons(seriesId: String): List<AdminSeason>
    /** Brings derived release state (series summaries) up to the store's clock. Call when a boundary has passed. */
    fun refreshReleases()
}

private fun round4(x: Double) = Math.round(x * 10_000) / 10_000.0
fun MetricRow.toMetrics(durationSec: Int, at: String?) = TitleMetrics(views, hook, completion,
    avgWatchedSec?.let { if (durationSec > 0) round4((it / durationSec).coerceAtMost(1.0)) else null }, problemRate, at)

/** Opaque keyset cursor: the last row's sort value and id. */
object Cursor {
    private val enc = java.util.Base64.getUrlEncoder().withoutPadding()
    private val dec = java.util.Base64.getUrlDecoder()
    fun encode(sort: String, value: String?, id: String) = enc.encodeToString("$sort\u0000${value ?: ""}\u0000${if (value == null) "n" else "v"}\u0000$id".toByteArray())
    /** (sort, value or null, id), or null if it's not a cursor for this sort. */
    fun decode(c: String, sort: String): Triple<String, String?, String>? = runCatching {
        val p = String(dec.decode(c)).split("\u0000")
        if (p.size != 4 || p[0] != sort) null else Triple(p[0], if (p[2] == "n") null else p[1], p[3])
    }.getOrNull()
}

/** The home screen: enabled rails in order, each resolved; empty rails left out. */
fun CatalogStore.home(): Home =
    Home(rails().filter { it.enabled }.map { r -> HomeRail(r.id, r.name, resolve(r, count = false).titles.map { it.title }) }.filter { it.titles.isNotEmpty() })

/** Pins go to their positions (1-based) after ranking; a pinned title isn't repeated elsewhere. */
fun applyPins(ranked: List<TitleRow>, pins: List<Pin>, pinned: Map<String, TitleRow>, limit: Int): List<TitleRow> {
    val valid = pins.filter { it.titleId in pinned }.sortedBy { it.position }
    val out = ranked.filter { r -> valid.none { it.titleId == r.title.id } }.toMutableList()
    for (p in valid) out.add((p.position - 1).coerceAtMost(out.size), pinned.getValue(p.titleId))
    return out.take(limit)
}

class MemoryStore(private val clock: Clock = Clock.systemUTC()) : CatalogStore {
    private val titles = LinkedHashMap<String, TitleRecord>()
    private val firstPublished = HashMap<String, Instant>()
    private val log = mutableListOf<Transition>()
    private var railList = listOf<RailDef>()
    private fun now() = clock.instant().toString()

    @Synchronized override fun upsert(title: Title, source: String): TitleRecord {
        val t = title.copy(series = null)
        if (t.kind == "episode") {
            val parent = titles[t.seriesId]?.title
            if (parent == null || parent.kind != "series") throw InvalidTitle("seriesId ${t.seriesId} is not a series")
            titles.values.firstOrNull { it.title.id != t.id && it.title.seriesId == t.seriesId && it.title.season == t.season && it.title.episode == t.episode }
                ?.let { throw DuplicateEpisode("season ${t.season} episode ${t.episode} of ${t.seriesId} is ${it.title.id}") }
        }
        val existing = titles[t.id]
        val rec = existing?.copy(title = t, updatedAt = now()) ?: TitleRecord(t, Status.RECEIVED, source, now())
        if (existing == null) log += Transition(t.id, null, Status.RECEIVED, source, null, now())
        titles[t.id] = rec
        return withScheduled(rec)
    }
    @Synchronized override fun get(id: String) = titles[id]?.let { withScheduled(it) }?.let { it.copy(title = withSummary(it.title)) }
    @Synchronized override fun all() = titles.values.map { withScheduled(it) }
    @Synchronized override fun transition(id: String, to: Status, actor: String, reason: String?): TitleRecord {
        val rec = titles[id] ?: throw NoSuchElementException(id)
        if (!Workflow.allows(rec.status, to)) throw IllegalTransition(rec.status, to)
        log += Transition(id, rec.status, to, actor, reason, now())
        if (to == Status.PUBLISHED) firstPublished.putIfAbsent(id, clock.instant())
        return rec.copy(status = to, updatedAt = now()).also { titles[id] = it }.let { withScheduled(it) }
    }
    @Synchronized override fun history(id: String) = log.filter { it.titleId == id }
    @Synchronized override fun rails() = railList
    @Synchronized override fun setRails(rails: List<RailDef>) { railList = rails }

    // Liveness and release state, computed from the clock on every read (the Postgres store keeps them in columns).
    private fun open(r: TitleRecord, at: Instant = clock.instant()) = r.status == Status.PUBLISHED &&
        r.title.from.let { it == null || !it.isAfter(at) } && r.title.until.let { it == null || it.isAfter(at) }
    private fun episodesOf(id: String) = titles.values.filter { it.title.seriesId == id }
    private fun isLive(r: TitleRecord): Boolean = when (r.title.kind) {
        "episode" -> open(r) && titles[r.title.seriesId]?.let { open(it) } == true
        "series" -> open(r) && episodesOf(r.title.id).any { open(it) }
        else -> open(r)
    }
    private fun releasedAt(r: TitleRecord) = r.title.from ?: firstPublished[r.title.id]
    private fun summary(id: String): SeriesSummary {
        val now = clock.instant()
        val eps = episodesOf(id)
        val released = eps.filter { open(it, now) }
        val last = released.mapNotNull { releasedAt(it) }.maxOrNull()
        val next = eps.filter { it.status == Status.PUBLISHED }.mapNotNull { it.title.from }.filter { it.isAfter(now) }.minOrNull()
        return SeriesSummary(next != null || (last != null && last.isAfter(now.minus(AIRING_WINDOW))),
            released.map { it.title.season }.distinct().size, released.size, last?.toString(), next?.toString())
    }
    private fun withSummary(t: Title) = if (t.kind == "series") t.copy(series = summary(t.id)) else t
    private fun withScheduled(r: TitleRecord) = r.copy(scheduled = r.status == Status.PUBLISHED && r.title.from?.isAfter(clock.instant()) == true)
    /** Newest: the year (for a series, its latest released episode's) then the release on this service. */
    private fun newestKey(r: TitleRow, period: Boolean = false): Pair<Int, Instant?> {
        val rec = titles.getValue(r.title.id)
        if (r.title.kind != "series") return r.title.year to releasedAt(rec)
        if (period) return r.title.year to episodesOf(r.title.id).filter { open(it) }.mapNotNull { releasedAt(it) }.maxOrNull()
        val released = episodesOf(r.title.id).filter { open(it) }
        return (released.maxOfOrNull { it.title.year } ?: r.title.year) to released.mapNotNull { releasedAt(it) }.maxOrNull()
    }

    @Synchronized override fun resolve(def: RailDef, countCap: Int, count: Boolean): Resolved {
        val live = titles.values.filter { it.title.kind != "episode" && isLive(it) }.map { row(it) }
        val rule = def.rule
        val candidates = if (def.kind == "editorial") def.titleIds.mapNotNull { id -> live.firstOrNull { it.title.id == id } }
            else live.filter { r ->
                val t = r.title
                (rule == null || ((rule.genres.isEmpty() || t.genres.any { it in rule.genres }) && (rule.types.isEmpty() || t.kind in rule.types) &&
                    (rule.yearFrom == null || t.year >= rule.yearFrom) && (rule.yearTo == null || t.year <= rule.yearTo)))
            }
        val views = compareByDescending<TitleRow> { it.metrics?.views30d ?: 0 }
        val ranked = when (def.ranking) {
            "editorial" -> candidates
            // A period rail (upper year bound) ranks by each title's own year; otherwise a series counts as new when an episode drops.
            "newest" -> { val period = rule?.yearTo != null
                candidates.sortedWith(compareByDescending<TitleRow> { newestKey(it, period).first }
                    .thenByDescending(nullsFirst()) { newestKey(it, period).second }.thenBy { it.title.id }) }
            "most_completed" -> candidates.sortedWith(compareByDescending<TitleRow> { it.metrics?.completion ?: -1.0 }.then(views).thenBy { it.title.id })
            else -> candidates.sortedWith(views.thenBy { it.title.id })
        }
        val pinned = def.pins.mapNotNull { p -> live.firstOrNull { it.title.id == p.titleId } }.associateBy { it.title.id }
        return Resolved(applyPins(ranked, def.pins, pinned, def.limit), minOf(candidates.size, countCap), candidates.size > countCap)
    }

    private var metrics = mapOf<String, Pair<MetricRow, String>>()
    @Synchronized override fun replaceMetrics(rows: List<MetricRow>) {
        val own = rows.filter { it.titleId in titles }.associate { it.titleId to (it to now()) }
        // A series has no sessions of its own: its views are its episodes' views.
        val perSeries = own.values.mapNotNull { (m, _) -> titles[m.titleId]?.title?.seriesId?.let { it to m.views } }
            .groupBy({ it.first }, { it.second }).mapValues { (id, v) -> MetricRow(id, v.sum(), v.sum()) to now() }
        metrics = own + perSeries
    }
    private fun row(r: TitleRecord) = withScheduled(r).let { rec ->
        TitleRow(withSummary(rec.title), rec.status, rec.source, rec.updatedAt, metrics[rec.title.id]?.let { (m, at) -> m.toMetrics(rec.title.durationSec, at) }, rec.scheduled)
    }

    @Synchronized override fun query(q: TitleQuery, countCap: Int): TitlePage {
        val matches = titles.values.asSequence()
            .filter { q.q.isNullOrBlank() || it.title.name.lowercase().contains(q.q.lowercase()) }
            .filter { q.status.isNullOrEmpty() || it.status in q.status }
            .filter { q.genre == null || q.genre in it.title.genres }
            .filter { q.types.isNullOrEmpty() || it.title.kind in q.types }
            .filter { q.seriesId == null || it.title.seriesId == q.seriesId }
            .filter { q.season == null || it.title.season == q.season }
            .map { row(it) }.toList()
        val byId = compareBy<TitleRow> { it.title.id }
        val sorted = when (q.sort) {
            "name" -> matches.sortedWith(compareBy<TitleRow> { it.title.name.lowercase() }.then(byId))
            "year" -> matches.sortedWith(compareByDescending<TitleRow> { it.title.year }.then(byId))
            "views30d" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.views30d ?: 0 }.then(byId))
            "hook" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.hook ?: -1.0 }.then(byId))
            "completion" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.completion ?: -1.0 }.then(byId))
            "episode" -> matches.sortedWith(compareBy<TitleRow> { it.title.season ?: 0 }.thenBy { it.title.episode ?: 0 }.then(byId))
            else -> matches.sortedWith(compareByDescending<TitleRow> { it.updatedAt }.then(byId))
        }
        val start = q.cursor?.let { c -> Cursor.decode(c, q.sort)?.let { (_, _, id) -> sorted.indexOfFirst { it.title.id == id } + 1 } } ?: 0
        val page = sorted.drop(start).take(q.limit)
        val more = start + page.size < sorted.size
        return TitlePage(page, if (more) Cursor.encode(q.sort, "m", page.last().title.id) else null,
            minOf(sorted.size, countCap), sorted.size > countCap)
    }

    @Synchronized override fun facets() = Facets(titles.size,
        titles.values.groupingBy { it.status.wire }.eachCount(),
        titles.values.flatMap { it.title.genres }.groupingBy { it }.eachCount())

    @Synchronized override fun live(id: String) = titles[id]?.takeIf { isLive(it) }?.let { r ->
        withSummary(inherit(r.title))
    }
    private fun inherit(t: Title) = if (t.kind == "episode" && t.genres.isEmpty()) t.copy(genres = titles[t.seriesId]?.title?.genres ?: emptyList()) else t
    @Synchronized override fun seriesPage(id: String): SeriesPage? {
        val s = titles[id]?.takeIf { it.title.kind == "series" && isLive(it) } ?: return null
        val seasons = episodesOf(id).filter { open(it) }.groupingBy { it.title.season!! }.eachCount().toSortedMap().map { (n, c) -> SeasonInfo(n, c) }
        return SeriesPage(withSummary(s.title), seasons)
    }
    @Synchronized override fun season(seriesId: String, season: Int): Season? {
        titles[seriesId]?.takeIf { it.title.kind == "series" && isLive(it) } ?: return null
        val eps = episodesOf(seriesId).filter { it.title.season == season && open(it) }.sortedBy { it.title.episode }.map { inherit(it.title) }
        return if (eps.isEmpty()) null else Season(seriesId, season, eps)
    }
    @Synchronized override fun nextBoundary(): Instant? {
        val now = clock.instant()
        return titles.values.filter { it.status == Status.PUBLISHED }.flatMap { listOfNotNull(it.title.from, it.title.until) }.filter { it.isAfter(now) }.minOrNull()
    }
    @Synchronized override fun seasons(seriesId: String): List<AdminSeason> = episodesOf(seriesId).groupBy { it.title.season!! }.toSortedMap().map { (n, eps) ->
        AdminSeason(n, eps.size, eps.count { open(it) }, eps.count { withScheduled(it).scheduled })
    }
    override fun refreshReleases() {} // computed on every read
}
