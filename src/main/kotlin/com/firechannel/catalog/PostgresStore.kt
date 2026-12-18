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
class PostgresStore(private val ds: DataSource, private val clock: Clock = Clock.systemUTC()) : CatalogStore {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private fun now() = Timestamp.from(clock.instant())

    companion object {
        fun connect(url: String, user: String, password: String): PostgresStore {
            val ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; username = user; this.password = password; maximumPoolSize = 8 })
            Flyway.configure().dataSource(ds).load().migrate()
            return PostgresStore(ds)
        }
    }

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
        val updated = c.prepareStatement("UPDATE titles SET data = ?::jsonb, updated_at = ? WHERE id = ?").use {
            it.setString(1, data); it.setTimestamp(2, now()); it.setString(3, title.id); it.executeUpdate()
        }
        if (updated == 0) {
            c.prepareStatement("INSERT INTO titles (id, data, status, source, updated_at) VALUES (?, ?::jsonb, ?, ?, ?)").use {
                it.setString(1, title.id); it.setString(2, data); it.setString(3, Status.RECEIVED.wire); it.setString(4, source); it.setTimestamp(5, now())
                it.executeUpdate()
            }
            history(c, title.id, null, Status.RECEIVED, source, null)
        }
        getIn(c, title.id)!!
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

    override fun rails(): List<Rail> = tx { c ->
        c.prepareStatement("SELECT * FROM rails ORDER BY position").use { st -> st.executeQuery().use { rs -> buildList {
            while (rs.next()) add(Rail(rs.getString("id"), rs.getString("name"), (rs.getArray("title_ids").array as Array<*>).map { it as String }))
        } } }
    }

    override fun setRails(rails: List<Rail>) = tx { c ->
        c.prepareStatement("DELETE FROM rails").use { it.executeUpdate() }
        c.prepareStatement("INSERT INTO rails (id, name, position, title_ids) VALUES (?, ?, ?, ?)").use { st ->
            rails.forEachIndexed { i, r ->
                st.setString(1, r.id); st.setString(2, r.name); st.setInt(3, i); st.setArray(4, c.createArrayOf("text", r.titleIds.toTypedArray()))
                st.addBatch()
            }
            st.executeBatch()
        }
        Unit
    }
}
