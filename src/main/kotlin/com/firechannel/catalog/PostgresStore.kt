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
        fun connect(url: String, user: String, password: String, poolSize: Int = 8): PostgresStore {
            val ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; username = user; this.password = password; maximumPoolSize = poolSize; minimumIdle = 1 })
            Flyway.configure().dataSource(ds).load().migrate()
            return PostgresStore(ds)
        }
    }

    override fun close() { (ds as? HikariDataSource)?.close() }

    private fun <T> tx(block: (Connection) -> T): T = ds.connection.use { c ->
        c.autoCommit = false
        try { block(c).also { c.commit() } } catch (e: Throwable) { c.rollback(); throw e }
    }

    private fun record(rs: java.sql.ResultSet) = TitleRecord(
        json.decodeFromString(Title.serializer(), rs.getString("data")), Status.parse(rs.getString("status"))!!,
        rs.getString("source"), rs.getTimestamp("updated_at").toInstant().toString())

    private fun history(c: Connection, id: String, from: Status?, to: Status, actor: String, reason: String?) =
        c.prepareStatement("INSERT INTO title_history (title_id, from_status, to_status, actor, reason, ts) VALUES (?,?,?,?,?,?)").use {
            it.setString(1, id); it.setString(2, from?.wire); it.setString(3, to.wire); it.setString(4, actor); it.setString(5, reason); it.setTimestamp(6, now())
            it.executeUpdate()
        }

    override fun upsert(title: Title, source: String): TitleRecord = tx { c ->
        val data = json.encodeToString(Title.serializer(), title)
        // The query columns (name, year, type, genres, duration) mirror the JSON so search, filters and sorts use indexes.
        val updated = c.prepareStatement("UPDATE titles SET data = ?::jsonb, updated_at = ?, name = ?, year = ?, type = ?, genres = ?, duration_sec = ? WHERE id = ?").use {
            it.setString(1, data); it.setTimestamp(2, now()); bindColumns(c, it, 3, title); it.setString(8, title.id); it.executeUpdate()
        }
        if (updated == 0) {
            c.prepareStatement("INSERT INTO titles (id, data, status, source, updated_at, name, year, type, genres, duration_sec) VALUES (?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)").use {
                it.setString(1, title.id); it.setString(2, data); it.setString(3, Status.RECEIVED.wire); it.setString(4, source); it.setTimestamp(5, now())
                bindColumns(c, it, 6, title)
                it.executeUpdate()
            }
            history(c, title.id, null, Status.RECEIVED, source, null)
        }
        getIn(c, title.id)!!
    }

    private fun bindColumns(c: Connection, st: java.sql.PreparedStatement, from: Int, t: Title) {
        st.setString(from, t.name); st.setInt(from + 1, t.year); st.setString(from + 2, t.type ?: "movie")
        st.setArray(from + 3, c.createArrayOf("text", t.genres.toTypedArray())); st.setInt(from + 4, t.durationSec)
    }

    private fun getIn(c: Connection, id: String): TitleRecord? =
        c.prepareStatement("SELECT * FROM titles WHERE id = ?").use { st -> st.setString(1, id); st.executeQuery().use { if (it.next()) record(it) else null } }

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
        c.prepareStatement("UPDATE titles SET status = ?, updated_at = ? WHERE id = ?").use {
            it.setString(1, to.wire); it.setTimestamp(2, now()); it.setString(3, id); it.executeUpdate()
        }
        history(c, id, from, to, actor, reason)
        getIn(c, id)!!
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
        return TitleRow(rec.title, rec.status, rec.source, rec.updatedAt, m)
    }

    override fun resolve(def: RailDef, countCap: Int, count: Boolean): Resolved = tx { c ->
        val where = mutableListOf("t.status = 'published'"); val binds = mutableListOf<(java.sql.PreparedStatement, Int) -> Unit>()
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
            "newest" -> "t.year DESC, t.updated_at DESC, t.id"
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
        val pinned = if (def.pins.isEmpty()) emptyMap() else c.prepareStatement("SELECT t.* FROM titles t WHERE t.status = 'published' AND t.id = ANY(?)").use { st ->
            st.setArray(1, c.createArrayOf("text", def.pins.map { it.titleId }.toTypedArray()))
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
        if (q.type != null) { where += "t.type = ?"; binds += { st, i -> st.setString(i, q.type) } }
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
                    rows += TitleRow(rec.title, rec.status, rec.source, rec.updatedAt, m)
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
        Unit
    }

}
