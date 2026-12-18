package com.firechannel.catalog

import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.File

/** Configuration from the environment only. The admin token is never defaulted outside CATALOG_ENV=dev. */
fun main() {
    val env = System.getenv()
    val dev = env["CATALOG_ENV"] == "dev"
    val adminToken = env["CATALOG_ADMIN_TOKEN"] ?: if (dev) "dev-only-admin-token-change-me-0123456789" else error("CATALOG_ADMIN_TOKEN is required")
    val store: CatalogStore = env["CATALOG_DB_URL"]?.let { PostgresStore.connect(it, env["CATALOG_DB_USER"] ?: "catalog", env["CATALOG_DB_PASSWORD"] ?: "") }
        ?: if (dev) MemoryStore() else error("CATALOG_DB_URL is required")
    env["CATALOG_SEED_FILE"]?.let { println("seeded ${Seed.load(store, File(it).readText())} titles from $it") }
    val assets = env["CATALOG_ASSETS_DIR"]?.let { File(it) }
    // Metrics read model: pull fc-qoe-ingest's 30-day rollup on a schedule (architecture §6.1a).
    env["CATALOG_METRICS_URL"]?.let { url -> MetricsSync(store, url).start(env["CATALOG_METRICS_EVERY_SEC"]?.toLong() ?: 60) }
    embeddedServer(Netty, port = env["PORT"]?.toInt() ?: 8097) { module(store, adminToken, assets) }.start(wait = true)
}
