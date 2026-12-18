package com.firechannel.catalog

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Refreshes the metrics read model from fc-qoe-ingest's per-title rollup (qoe-ingest.yaml GET /v1/metrics/titles). */
class MetricsSync(private val store: CatalogStore, private val url: String) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }

    fun once(): Int {
        val res = client.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString())
        check(res.statusCode() == 200) { "metrics: HTTP ${res.statusCode()}" }
        val rows = json.decodeFromString(ListSerializer(MetricRow.serializer()), res.body())
        store.replaceMetrics(rows)
        return rows.size
    }

    fun start(everySec: Long) {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "metrics-sync").apply { isDaemon = true } }.scheduleWithFixedDelay({
            runCatching { once() }.onFailure { System.err.println("metrics sync failed: ${it.message}") }
        }, 0, everySec, TimeUnit.SECONDS)
    }
}
