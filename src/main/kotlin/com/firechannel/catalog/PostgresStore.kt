package com.firechannel.catalog

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.Timestamp
import java.time.Clock
import javax.sql.DataSource

/** Postgres-backed catalog. Migrations (src/main/resources/db/migration) run on connect. */
class PostgresStore(private val ds: DataSource, private val clock: Clock = Clock.systemUTC()) : CatalogStore, AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private fun now() = Timestamp.from(clock.instant())

    companion object {
        fun connect(url: String, user: String, password: String, poolSize: Int = 8, clock: Clock = Clock.systemUTC()): PostgresStore {
            val ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; username = user; this.password = password; maximumPoolSize = poolSize; minimumIdle = 1 })
            Flyway.configure().dataSource(ds).load().migrate()
            return PostgresStore(ds, clock)
        }
    }

    override fun close() { (ds as? HikariDataSource)?.close() }

    private fun <T> tx(block: (Connection) -> T): T = ds.connection.use { c ->
        c.autoCommit = false
        try { block(c).also { c.commit() } } catch (e: Throwable) { c.rollback(); throw e }
    }

    private fun record(rs: java.sql.ResultSet): TitleRecord {
        val status = Status.parse(rs.getString("status"))!!
        val from = rs.getTimestamp("available_from")?.toInstant()
        return TitleRecord(json.decodeFromString(Title.serializer(), rs.getString("data")), status, rs.getString("source"),
            rs.getTimestamp("updated_at").toInstant().toString(), status == Status.PUBLISHED && from != null && from.isAfter(clock.instant()))
    }

    /** A series' summary from its derived columns (see refreshSeries). */
    private fun summary(rs: java.sql.ResultSet): SeriesSummary {
        val last = rs.getTimestamp("s_last_released_at")?.toInstant(); val next = rs.getTimestamp("s_next_release_at")?.toInstant()
        val now = clock.instant()
        return SeriesSummary(next?.isAfter(now) == true || (last != null && last.isAfter(now.minus(AIRING_WINDOW))),
            rs.getInt("s_season_count"), rs.getInt("s_episode_count"), last?.toString(), next?.takeIf { it.isAfter(now) }?.toString())
    }
    private fun withSummary(rs: java.sql.ResultSet, t: Title) = if (t.kind == "series") t.copy(series = summary(rs)) else t

    /** Published and inside its window, at the store's clock (bind [now] twice). */
    private fun openSql(a: String) = "$a.status = 'published' AND ($a.available_from IS NULL OR $a.available_from <= ?) AND ($a.available_until IS NULL OR $a.available_until > ?)"
    private fun ts(i: java.time.Instant) = Timestamp.from(i)

    private fun history(c: Connection, id: String, from: Status?, to: Status, actor: String, reason: String?) =
        c.prepareStatement("INSERT INTO title_history (title_id, from_status, to_status, actor, reason, ts) VALUES (?,?,?,?,?,?)").use {
            it.setString(1, id); it.setString(2, from?.wire); it.setString(3, to.wire); it.setString(4, actor); it.setString(5, reason); it.setTimestamp(6, now())
            it.executeUpdate()
        }

    override fun upsert(title: Title, source: String): TitleRecord = try { tx { c ->
        val t = title.copy(series = null)
        if (t.kind == "episode") {
            val parentType = c.prepareStatement("SELECT type FROM titles WHERE id = ?").use { st -> st.setString(1, t.seriesId); st.executeQuery().use { if (it.next()) it.getString(1) else null } }
            if (parentType != "series") throw InvalidTitle("seriesId ${t.seriesId} is not a series")
        }
        val previousSeries = c.prepareStatement("SELECT series_id FROM titles WHERE id = ?").use { st -> st.setString(1, t.id); st.executeQuery().use { if (it.next()) it.getString(1) else null } }
        val data = json.encodeToString(Title.serializer(), t)
        // The query columns mirror the JSON so search, filters, sorts and release checks use indexes.
        val updated = c.prepareStatement("""UPDATE titles SET data = ?::jsonb, updated_at = ?, name = ?, year = ?, type = ?, genres = ?, duration_sec = ?,
            series_id = ?, season = ?, episode = ?, available_from = ?, available_until = ? WHERE id = ?""").use {
            it.setString(1, data); it.setTimestamp(2, now()); bindColumns(c, it, 3, t); it.setString(13, t.id); it.executeUpdate()
        }
        if (updated == 0) {
            c.prepareStatement("""INSERT INTO titles (id, data, status, source, updated_at, name, year, type, genres, duration_sec, series_id, season, episode,
                available_from, available_until) VALUES (?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""").use {
                it.setString(1, t.id); it.setString(2, data); it.setString(3, Status.RECEIVED.wire); it.setString(4, source); it.setTimestamp(5, now())
                bindColumns(c, it, 6, t)
                it.executeUpdate()
            }
            history(c, t.id, null, Status.RECEIVED, source, null)
        }
        released(c, t.id)
        refreshSeries(c, listOfNotNull(t.seriesId, previousSeries).distinct())
        getIn(c, t.id)!!
    } } catch (e: java.sql.SQLException) {
        if (e.sqlState == "23505") throw DuplicateEpisode("season ${title.season} episode ${title.episode} of ${title.seriesId} is taken") else throw e
    }

    private fun bindColumns(c: Connection, st: java.sql.PreparedStatement, from: Int, t: Title) {
        st.setString(from, t.name); st.setInt(from + 1, t.year); st.setString(from + 2, t.kind)
        st.setArray(from + 3, c.createArrayOf("text", t.genres.toTypedArray())); st.setInt(from + 4, t.durationSec)
        st.setString(from + 5, t.seriesId); st.setObject(from + 6, t.season); st.setObject(from + 7, t.episode)
        st.setTimestamp(from + 8, t.from?.let { ts(it) }); st.setTimestamp(from + 9, t.until?.let { ts(it) })
    }

    /** A title's release on this service: its availableFrom, else when it was first published. A series' comes from its episodes. */
    private fun released(c: Connection, id: String) =
        c.prepareStatement("UPDATE titles SET released_at = COALESCE(available_from, first_published_at) WHERE id = ? AND type <> 'series'").use { it.setString(1, id); it.executeUpdate() }

    /** Recomputes series release state from their episodes as of the store's clock. */
    private fun refreshSeries(c: Connection, ids: List<String>) {
        if (ids.isEmpty()) return
        val now = ts(clock.instant())
        c.prepareStatement("""
            UPDATE titles s SET s_season_count = x.seasons, s_episode_count = x.eps, s_last_released_at = x.last,
                s_next_release_at = x.next, s_rank_year = x.maxyear, released_at = x.last
            FROM (
                SELECT sid,
                    count(e.id) FILTER (WHERE e.rel) AS eps,
                    count(DISTINCT e.season) FILTER (WHERE e.rel) AS seasons,
                    max(e.released_at) FILTER (WHERE e.rel) AS last,
                    max(e.year) FILTER (WHERE e.rel) AS maxyear,
                    min(e.available_from) FILTER (WHERE e.status = 'published' AND e.available_from > ?) AS next
                FROM unnest(?::text[]) AS sid
                LEFT JOIN LATERAL (
                    SELECT e.id, e.season, e.released_at, e.year, e.status, e.available_from, (${openSql("e")}) AS rel
                    FROM titles e WHERE e.series_id = sid
                ) e ON true
                GROUP BY sid
            ) x
            WHERE s.id = x.sid AND s.type = 'series'""").use { st ->
            st.setTimestamp(1, now); st.setArray(2, c.createArrayOf("text", ids.toTypedArray())); st.setTimestamp(3, now); st.setTimestamp(4, now)
            st.executeUpdate()
        }
    }

    private fun getIn(c: Connection, id: String): TitleRecord? =
        c.prepareStatement("SELECT * FROM titles WHERE id = ?").use { st -> st.setString(1, id); st.executeQuery().use { rs ->
            if (rs.next()) record(rs).let { it.copy(title = withSummary(rs, it.title)) } else null } }

    override fun get(id: String) = tx { getIn(it, id) }

    override fun all(): List<TitleRecord> = tx { c ->
        c.prepareStatement("SELECT * FROM titles ORDER BY id").use { st -> st.executeQuery().use { rs -> buildList { while (rs.next()) add(record(rs)) } } }
    }

    override fun transition(id: String, to: Status, actor: String, reason: String?): TitleRecord = tx { c ->
        // Row lock: two admins (or an admin and a worker) can't both move the same title from the same state.
        val from = c.prepareStatement("SELECT status FROM titles WHERE id = ? FOR UPDATE").use { st ->
            st.setString(1, id); st.executeQuery().use { if (it.next()) Status.parse(it.getString(1))!! else throw NoSuchElementException(id) }
        }
        if (!Workflow.allows(from, to)) throw IllegalTransition(from, to)
        c.prepareStatement("""UPDATE titles SET status = ?, updated_at = ?,
            first_published_at = CASE WHEN ? THEN COALESCE(first_published_at, ?) ELSE first_published_at END WHERE id = ?""").use {
            it.setString(1, to.wire); it.setTimestamp(2, now()); it.setBoolean(3, to == Status.PUBLISHED); it.setTimestamp(4, now()); it.setString(5, id); it.executeUpdate()
        }
        history(c, id, from, to, actor, reason)
        released(c, id)
        val rec = getIn(c, id)!!
        rec.title.seriesId?.let { refreshSeries(c, listOf(it)) }
        rec
    }

    override fun history(id: String): List<Transition> = tx { c ->
        c.prepareStatement("SELECT * FROM title_history WHERE title_id = ? ORDER BY seq").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(Transition(id, rs.getString("from_status")?.let { Status.parse(it) },
                Status.parse(rs.getString("to_status"))!!, rs.getString("actor"), rs.getString("reason"), rs.getTimestamp("ts").toInstant().toString())) } }
        }
    }

    override fun rails(): List<RailDef> = tx { c ->
        c.prepareStatement("SELECT def FROM rails ORDER BY position").use { st -> st.executeQuery().use { rs -> buildList {
            while (rs.next()) add(json.decodeFromString(RailDef.serializer(), rs.getString(1)))
        } } }
    }

    override fun setRails(rails: List<RailDef>) = tx { c ->
        c.prepareStatement("DELETE FROM rails").use { it.executeUpdate() }
        c.prepareStatement("INSERT INTO rails (id, name, position, def) VALUES (?, ?, ?, ?::jsonb)").use { st ->
            rails.forEachIndexed { i, r ->
                st.setString(1, r.id); st.setString(2, r.name); st.setInt(3, i); st.setString(4, json.encodeToString(RailDef.serializer(), r)); st.addBatch()
            }
            st.executeBatch()
        }
        Unit
    }

    private fun titleRow(rs: java.sql.ResultSet): TitleRow {
        val rec = record(rs)
        val m = rs.getTimestamp("m_updated_at")?.let { at ->
            MetricRow(rec.title.id, rs.getInt("m_views30d"), rs.getInt("m_sessions"), rs.getObject("m_hook") as Double?, rs.getObject("m_completion") as Double?,
                rs.getObject("m_avg_watched") as Double?, rs.getObject("m_problem_rate") as Double?)
                .toMetrics(rec.title.durationSec, at.toInstant().toString())
        }
        return TitleRow(withSummary(rs, rec.title), rec.status, rec.source, rec.updatedAt, m, rec.scheduled)
    }

    override fun resolve(def: RailDef, countCap: Int, count: Boolean): Resolved = tx { c ->
        // Live, never an episode, and a series only once it has a released episode.
        val now = ts(clock.instant())
        val where = mutableListOf(openSql("t"), "t.type <> 'episode'", "(t.type <> 'series' OR t.s_episode_count > 0)")
        val binds = mutableListOf<(java.sql.PreparedStatement, Int) -> Unit>({ st, i -> st.setTimestamp(i, now) }, { st, i -> st.setTimestamp(i, now) })
        val rule = def.rule
        if (def.kind == "editorial") {
            where += "t.id = ANY(?)"; binds += { st, i -> st.setArray(i, c.createArrayOf("text", def.titleIds.toTypedArray())) }
        } else if (rule != null) {
            if (rule.genres.isNotEmpty()) { where += "t.genres && ?"; binds += { st, i -> st.setArray(i, c.createArrayOf("text", rule.genres.toTypedArray())) } }
            if (rule.types.isNotEmpty()) { where += "t.type = ANY(?)"; binds += { st, i -> st.setArray(i, c.createArrayOf("text", rule.types.toTypedArray())) } }
            rule.yearFrom?.let { y -> where += "t.year >= ?"; binds += { st, i -> st.setInt(i, y) } }
            rule.yearTo?.let { y -> where += "t.year <= ?"; binds += { st, i -> st.setInt(i, y) } }
        }
        val order = when (def.ranking) {
            "editorial" -> "array_position(?::text[], t.id)"
            // A period rail (upper year bound) ranks by each title's own year; otherwise a series counts as new when an episode drops.
            "newest" -> if (rule?.yearTo != null) "t.year DESC, t.released_at DESC NULLS LAST, t.id"
                else "COALESCE(t.s_rank_year, t.year) DESC, t.released_at DESC NULLS LAST, t.id"
            "most_completed" -> "COALESCE(t.m_completion, -1) DESC, t.m_views30d DESC, t.id"
            else -> "t.m_views30d DESC, t.id"
        }
        val whereSql = where.joinToString(" AND ")
        fun bindWhere(st: java.sql.PreparedStatement): Int { var i = 1; for (b in binds) { b(st, i); i++ }; return i }
        val ranked = c.prepareStatement("SELECT t.* FROM titles t WHERE $whereSql ORDER BY $order LIMIT ?").use { st ->
            var i = bindWhere(st)
            if (def.ranking == "editorial") { st.setArray(i, c.createArrayOf("text", def.titleIds.toTypedArray())); i++ }
            st.setInt(i, def.limit + def.pins.size)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(titleRow(rs)) } }
        }
        // The home screen never shows counts, so it skips them; the admin preview asks for them.
        val matched = if (!count) ranked.size else c.prepareStatement("SELECT count(*) FROM (SELECT 1 FROM titles t WHERE $whereSql LIMIT ?) x").use { st ->
            st.setInt(bindWhere(st), countCap + 1); st.executeQuery().use { it.next(); it.getInt(1) }
        }
        val pinned = if (def.pins.isEmpty()) emptyMap() else c.prepareStatement("SELECT t.* FROM titles t WHERE ${where.take(3).joinToString(" AND ")} AND t.id = ANY(?)").use { st ->
            st.setTimestamp(1, now); st.setTimestamp(2, now); st.setArray(3, c.createArrayOf("text", def.pins.map { it.titleId }.toTypedArray()))
            st.executeQuery().use { rs -> buildMap { while (rs.next()) titleRow(rs).let { put(it.title.id, it) } } }
        }
        Resolved(applyPins(ranked, def.pins, pinned, def.limit), minOf(matched, countCap), matched > countCap)
    }

    // Sort expression, direction (true = descending) and how to bind a cursor value. Ties always break on id ascending.
    private data class SortSpec(val expr: String, val desc: Boolean, val bind: (java.sql.PreparedStatement, Int, String) -> Unit, val read: (java.sql.ResultSet) -> String)
    private val sorts = mapOf(
        "updated" to SortSpec("t.updated_at", true, { st, i, v -> st.setTimestamp(i, Timestamp.from(java.time.Instant.parse(v))) }, { it.getTimestamp("sort_v").toInstant().toString() }),
        "name" to SortSpec("lower(t.name)", false, { st, i, v -> st.setString(i, v) }, { it.getString("sort_v") }),
        "year" to SortSpec("COALESCE(t.year, -1)", true, { st, i, v -> st.setInt(i, v.toInt()) }, { it.getInt("sort_v").toString() }),
        "views30d" to SortSpec("t.m_views30d", true, { st, i, v -> st.setInt(i, v.toInt()) }, { it.getInt("sort_v").toString() }),
        "hook" to SortSpec("COALESCE(t.m_hook, -1)", true, { st, i, v -> st.setDouble(i, v.toDouble()) }, { it.getDouble("sort_v").toString() }),
        "completion" to SortSpec("COALESCE(t.m_completion, -1)", true, { st, i, v -> st.setDouble(i, v.toDouble()) }, { it.getDouble("sort_v").toString() }),
        "episode" to SortSpec("(COALESCE(t.season, 0)::bigint * 1000000 + COALESCE(t.episode, 0))", false, { st, i, v -> st.setLong(i, v.toLong()) }, { it.getLong("sort_v").toString() }),
    )

    override fun query(q: TitleQuery, countCap: Int): TitlePage = tx { c ->
        val spec = sorts[q.sort] ?: sorts.getValue("updated")
        val where = mutableListOf<String>(); val binds = mutableListOf<(java.sql.PreparedStatement, Int) -> Unit>()
        if (!q.q.isNullOrBlank()) {
            val like = "%" + q.q.lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            where += "lower(t.name) LIKE ?"; binds += { st, i -> st.setString(i, like) }
        }
        if (!q.status.isNullOrEmpty()) { where += "t.status = ANY(?)"; binds += { st, i -> st.setArray(i, c.createArrayOf("text", q.status.map { it.wire }.toTypedArray())) } }
        if (q.genre != null) { where += "t.genres @> ARRAY[?]::text[]"; binds += { st, i -> st.setString(i, q.genre) } }
        if (!q.types.isNullOrEmpty()) { where += "t.type = ANY(?)"; binds += { st, i -> st.setArray(i, c.createArrayOf("text", q.types.toTypedArray())) } }
        if (q.seriesId != null) { where += "t.series_id = ?"; binds += { st, i -> st.setString(i, q.seriesId) } }
        if (q.season != null) { where += "t.season = ?"; binds += { st, i -> st.setInt(i, q.season) } }
        val filters = where.toList(); val filterBinds = binds.toList()
        val cursor = q.cursor?.let { Cursor.decode(it, q.sort) }
        if (cursor != null) {
            val (_, v, id) = cursor
            // Keyset: rows after (v, id) in (expr desc|asc, id asc) order.
            where += "(${spec.expr} ${if (spec.desc) "<" else ">"} ? OR (${spec.expr} = ? AND t.id > ?))"
            binds += { st, i -> spec.bind(st, i, v!!); spec.bind(st, i + 1, v); st.setString(i + 2, id) }
        }
        val from = "FROM titles t"
        fun whereSql(w: List<String>) = if (w.isEmpty()) "" else "WHERE " + w.joinToString(" AND ")
        fun bindAll(st: java.sql.PreparedStatement, b: List<(java.sql.PreparedStatement, Int) -> Unit>) {
            var i = 1
            for (f in b) { f(st, i); i += if (f === binds.lastOrNull() && cursor != null) 3 else 1 }
        }
        val sql = """SELECT t.*, ${spec.expr} AS sort_v
            $from ${whereSql(where)} ORDER BY ${spec.expr} ${if (spec.desc) "DESC" else "ASC"}, t.id ASC LIMIT ?"""
        val rows = mutableListOf<TitleRow>(); var lastSort: String? = null
        c.prepareStatement(sql).use { st ->
            bindAll(st, binds); st.setInt(binds.size + (if (cursor != null) 2 else 0) + 1, q.limit + 1)
            st.executeQuery().use { rs ->
                while (rs.next() && rows.size < q.limit + 1) {
                    val rec = record(rs)
                    val m = rs.getTimestamp("m_updated_at")?.let { at ->
                        MetricRow(rec.title.id, rs.getInt("m_views30d"), rs.getInt("m_sessions"), rs.getObject("m_hook") as Double?, rs.getObject("m_completion") as Double?,
                            rs.getObject("m_avg_watched") as Double?, rs.getObject("m_problem_rate") as Double?)
                            .toMetrics(rec.title.durationSec, at.toInstant().toString())
                    }
                    if (rows.size < q.limit) lastSort = spec.read(rs)
                    rows += TitleRow(withSummary(rs, rec.title), rec.status, rec.source, rec.updatedAt, m, rec.scheduled)
                }
            }
        }
        val more = rows.size > q.limit
        val page = rows.take(q.limit)
        val count = c.prepareStatement("SELECT count(*) FROM (SELECT 1 $from ${whereSql(filters)} LIMIT ?) x").use { st ->
            var i = 1; for (f in filterBinds) { f(st, i); i++ }
            st.setInt(i, countCap + 1)
            st.executeQuery().use { it.next(); it.getInt(1) }
        }
        TitlePage(page, if (more) Cursor.encode(q.sort, lastSort, page.last().title.id) else null, minOf(count, countCap), count > countCap)
    }

    // Facets scan the table, so they're cached for a minute; they feed filter counts, not decisions.
    @Volatile private var facetCache: Pair<Long, Facets>? = null
    override fun facets(): Facets {
        facetCache?.let { (at, f) -> if (System.currentTimeMillis() - at < 60_000) return f }
        return tx { c ->
            val status = c.prepareStatement("SELECT status, count(*) FROM titles GROUP BY status").use { st ->
                st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getInt(2)) } }
            }
            val genres = c.prepareStatement("SELECT g, count(*) FROM titles, unnest(genres) g GROUP BY g ORDER BY 2 DESC LIMIT 200").use { st ->
                st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getInt(2)) } }
            }
            Facets(status.values.sum(), status, genres)
        }.also { facetCache = System.currentTimeMillis() to it }
    }

    override fun replaceMetrics(rows: List<MetricRow>) = tx { c ->
        // Clear only rows that had metrics (partial index), then write the new rollup.
        c.prepareStatement("""UPDATE titles SET m_views30d = 0, m_sessions = NULL, m_hook = NULL, m_completion = NULL, m_avg_watched = NULL,
            m_problem_rate = NULL, m_updated_at = NULL WHERE m_updated_at IS NOT NULL""").use { it.executeUpdate() }
        c.prepareStatement("""UPDATE titles SET m_views30d = ?, m_sessions = ?, m_hook = ?, m_completion = ?, m_avg_watched = ?, m_problem_rate = ?,
            m_updated_at = ? WHERE id = ?""").use { st ->
            for (r in rows) {
                st.setInt(1, r.views); st.setInt(2, r.sessions); st.setObject(3, r.hook); st.setObject(4, r.completion)
                st.setObject(5, r.avgWatchedSec); st.setObject(6, r.problemRate); st.setTimestamp(7, now()); st.setString(8, r.titleId); st.addBatch()
            }
            st.executeBatch()
        }
        // A series has no sessions of its own: its views are its episodes' views.
        c.prepareStatement("""UPDATE titles s SET m_views30d = x.v, m_sessions = x.v, m_updated_at = ?
            FROM (SELECT series_id, sum(m_views30d)::int AS v FROM titles WHERE series_id IS NOT NULL AND m_updated_at IS NOT NULL GROUP BY series_id) x
            WHERE s.id = x.series_id""").use { it.setTimestamp(1, now()); it.executeUpdate() }
        Unit
    }

    // Read API (architecture §6.1c).
    private fun row(c: Connection, sql: String, bind: (java.sql.PreparedStatement) -> Unit) =
        c.prepareStatement(sql).use { st -> bind(st); st.executeQuery().use { rs -> if (rs.next()) withSummary(rs, record(rs).title) to rs.getInt("s_episode_count") else null } }
    private fun liveSeries(c: Connection, id: String, now: Timestamp) =
        row(c, "SELECT * FROM titles t WHERE t.id = ? AND t.type = 'series' AND ${openSql("t")}") { it.setString(1, id); it.setTimestamp(2, now); it.setTimestamp(3, now) }
    private fun inherit(t: Title, series: Title) = if (t.genres.isEmpty()) t.copy(genres = series.genres) else t

    override fun live(id: String): Title? = tx { c ->
        val now = ts(clock.instant())
        val (t, eps) = row(c, "SELECT * FROM titles t WHERE t.id = ? AND ${openSql("t")}") { it.setString(1, id); it.setTimestamp(2, now); it.setTimestamp(3, now) } ?: return@tx null
        when (t.kind) {
            "series" -> t.takeIf { eps > 0 }
            "episode" -> liveSeries(c, t.seriesId!!, now)?.let { (s, _) -> inherit(t, s) }
            else -> t
        }
    }

    override fun seriesPage(id: String): SeriesPage? = tx { c ->
        val now = ts(clock.instant())
        val (s, eps) = liveSeries(c, id, now) ?: return@tx null
        if (eps == 0) return@tx null
        val seasons = c.prepareStatement("SELECT season, count(*) FROM titles t WHERE t.series_id = ? AND ${openSql("t")} GROUP BY season ORDER BY season").use { st ->
            st.setString(1, id); st.setTimestamp(2, now); st.setTimestamp(3, now)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(SeasonInfo(rs.getInt(1), rs.getInt(2))) } }
        }
        SeriesPage(s, seasons)
    }

    override fun season(seriesId: String, season: Int): Season? = tx { c ->
        val now = ts(clock.instant())
        val (s, _) = liveSeries(c, seriesId, now) ?: return@tx null
        val eps = c.prepareStatement("SELECT * FROM titles t WHERE t.series_id = ? AND t.season = ? AND ${openSql("t")} ORDER BY t.episode").use { st ->
            st.setString(1, seriesId); st.setInt(2, season); st.setTimestamp(3, now); st.setTimestamp(4, now)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(inherit(record(rs).title, s)) } }
        }
        if (eps.isEmpty()) null else Season(seriesId, season, eps)
    }

    override fun nextBoundary(): java.time.Instant? = tx { c ->
        val now = ts(clock.instant())
        c.prepareStatement("""SELECT least(
            (SELECT min(available_from) FROM titles WHERE available_from > ? AND status = 'published'),
            (SELECT min(available_until) FROM titles WHERE available_until > ? AND status = 'published'))""").use { st ->
            st.setTimestamp(1, now); st.setTimestamp(2, now)
            st.executeQuery().use { it.next(); it.getTimestamp(1)?.toInstant() }
        }
    }

    override fun seasons(seriesId: String): List<AdminSeason> = tx { c ->
        val now = ts(clock.instant())
        c.prepareStatement("""SELECT t.season, count(*), count(*) FILTER (WHERE ${openSql("t")}),
                count(*) FILTER (WHERE t.status = 'published' AND t.available_from > ?)
            FROM titles t WHERE t.series_id = ? GROUP BY t.season ORDER BY t.season""").use { st ->
            st.setTimestamp(1, now); st.setTimestamp(2, now); st.setTimestamp(3, now); st.setString(4, seriesId)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(AdminSeason(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4))) } }
        }
    }

    @Volatile private var releasedUpTo: java.time.Instant = java.time.Instant.EPOCH
    @Synchronized override fun refreshReleases() = tx { c ->
        val now = clock.instant()
        // Series whose episodes opened or closed since the last refresh.
        val due = c.prepareStatement("""SELECT DISTINCT series_id FROM titles WHERE series_id IS NOT NULL AND
            ((available_from > ? AND available_from <= ?) OR (available_until > ? AND available_until <= ?))""").use { st ->
            st.setTimestamp(1, ts(releasedUpTo)); st.setTimestamp(2, ts(now)); st.setTimestamp(3, ts(releasedUpTo)); st.setTimestamp(4, ts(now))
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        refreshSeries(c, due)
        releasedUpTo = now
    }
}
