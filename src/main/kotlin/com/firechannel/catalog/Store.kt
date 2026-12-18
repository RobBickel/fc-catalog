package com.firechannel.catalog

import java.time.Clock

class IllegalTransition(val from: Status, val to: Status) : RuntimeException("cannot go from ${from.wire} to ${to.wire}")

/** Catalog persistence. Postgres in production (PostgresStore); MemoryStore for fast API tests. */
interface CatalogStore {
    /** Creates a title as `received`, or updates its metadata keeping its status. */
    fun upsert(title: Title, source: String): TitleRecord
    fun get(id: String): TitleRecord?
    fun all(): List<TitleRecord>
    /** Applies a workflow transition and records it; throws IllegalTransition if the workflow forbids it. */
    fun transition(id: String, to: Status, actor: String, reason: String?): TitleRecord
    fun history(id: String): List<Transition>
    fun rails(): List<Rail>
    fun setRails(rails: List<Rail>)

    /** Server-side search/filter/sort with keyset paging. Totals are exact up to countCap, then flagged as estimates. */
    fun query(q: TitleQuery, countCap: Int = 10_000): TitlePage
    fun facets(): Facets
    /** Replaces the metrics read model with a fresh rollup from fc-qoe-ingest (titles absent from it have no views). */
    fun replaceMetrics(rows: List<MetricRow>)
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

/** The home screen: rails in order, each with only its published titles; empty rails left out. */
fun CatalogStore.home(): Home {
    val published = all().filter { it.status == Status.PUBLISHED }.associateBy { it.title.id }
    return Home(rails().map { r -> HomeRail(r.id, r.name, r.titleIds.mapNotNull { published[it]?.title }) }.filter { it.titles.isNotEmpty() })
}

class MemoryStore(private val clock: Clock = Clock.systemUTC()) : CatalogStore {
    private val titles = LinkedHashMap<String, TitleRecord>()
    private val log = mutableListOf<Transition>()
    private var railList = listOf<Rail>()
    private fun now() = clock.instant().toString()

    @Synchronized override fun upsert(title: Title, source: String): TitleRecord {
        val existing = titles[title.id]
        val rec = existing?.copy(title = title, updatedAt = now()) ?: TitleRecord(title, Status.RECEIVED, source, now())
        if (existing == null) log += Transition(title.id, null, Status.RECEIVED, source, null, now())
        titles[title.id] = rec
        return rec
    }
    @Synchronized override fun get(id: String) = titles[id]
    @Synchronized override fun all() = titles.values.toList()
    @Synchronized override fun transition(id: String, to: Status, actor: String, reason: String?): TitleRecord {
        val rec = titles[id] ?: throw NoSuchElementException(id)
        if (!Workflow.allows(rec.status, to)) throw IllegalTransition(rec.status, to)
        log += Transition(id, rec.status, to, actor, reason, now())
        return rec.copy(status = to, updatedAt = now()).also { titles[id] = it }
    }
    @Synchronized override fun history(id: String) = log.filter { it.titleId == id }
    @Synchronized override fun rails() = railList
    @Synchronized override fun setRails(rails: List<Rail>) { railList = rails }

    private var metrics = mapOf<String, Pair<MetricRow, String>>()
    @Synchronized override fun replaceMetrics(rows: List<MetricRow>) { metrics = rows.filter { it.titleId in titles }.associate { it.titleId to (it to now()) } }
    private fun row(r: TitleRecord) = TitleRow(r.title, r.status, r.source, r.updatedAt, metrics[r.title.id]?.let { (m, at) -> m.toMetrics(r.title.durationSec, at) })

    @Synchronized override fun query(q: TitleQuery, countCap: Int): TitlePage {
        val matches = titles.values.asSequence()
            .filter { q.q.isNullOrBlank() || it.title.name.lowercase().contains(q.q.lowercase()) }
            .filter { q.status.isNullOrEmpty() || it.status in q.status }
            .filter { q.genre == null || q.genre in it.title.genres }
            .filter { q.type == null || (it.title.type ?: "movie") == q.type }
            .map { row(it) }.toList()
        val byId = compareBy<TitleRow> { it.title.id }
        val sorted = when (q.sort) {
            "name" -> matches.sortedWith(compareBy<TitleRow> { it.title.name.lowercase() }.then(byId))
            "year" -> matches.sortedWith(compareByDescending<TitleRow> { it.title.year }.then(byId))
            "views30d" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.views30d ?: 0 }.then(byId))
            "hook" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.hook ?: -1.0 }.then(byId))
            "completion" -> matches.sortedWith(compareByDescending<TitleRow> { it.metrics?.completion ?: -1.0 }.then(byId))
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
}
