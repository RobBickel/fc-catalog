package com.firechannel.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Matches fc-contracts openapi/catalog.yaml (Title, Stream, Artwork, Rail, Home). */
@Serializable data class Drm(val scheme: String, val licenseUrl: String? = null)
@Serializable data class Stream(val url: String, val format: String, val drm: Drm? = null)
@Serializable data class Artwork(val thumbnail: String, val backdrop: String, val credit: String? = null)
@Serializable data class Title(
    val id: String, val name: String, val synopsis: String, val year: Int, val durationSec: Int, val accent: String,
    val stream: Stream, val artwork: Artwork? = null,
    val type: String? = null, val genres: List<String> = emptyList(),
)
@Serializable data class HomeRail(val id: String, val name: String, val titles: List<Title>)
@Serializable data class Home(val rails: List<HomeRail>)

/**
 * A rail definition (architecture §6.1b, catalog-admin.yaml RailDefinition): a collection rule or editorial picks, a
 * ranking, optional pins and a size. Resolved the same way for every viewer (non-personal for now).
 */
@Serializable data class RailRule(val genres: List<String> = emptyList(), val types: List<String> = emptyList(), val yearFrom: Int? = null, val yearTo: Int? = null)
@Serializable data class Pin(val titleId: String, val position: Int)
@Serializable data class RailDef(
    val id: String, val name: String, val kind: String = "editorial", val rule: RailRule? = null, val titleIds: List<String> = emptyList(),
    val ranking: String = "editorial", val pins: List<Pin> = emptyList(), val limit: Int = 40, val enabled: Boolean = true,
) {
    /** Why this definition can't be saved, or empty. */
    fun problems(): List<String> = listOfNotNull(
        "id must be lowercase letters, digits and dashes".takeIf { !Regex("^[a-z0-9-]+$").matches(id) },
        "kind must be collection or editorial".takeIf { kind !in setOf("collection", "editorial") },
        "ranking must be one of $RANKINGS".takeIf { ranking !in RANKINGS },
        "editorial ranking needs an editorial rail (collections have no hand order)".takeIf { ranking == "editorial" && kind != "editorial" },
        "a collection needs a rule (genres, types or years)".takeIf { kind == "collection" && (rule == null || (rule.genres.isEmpty() && rule.types.isEmpty() && rule.yearFrom == null && rule.yearTo == null)) },
        "limit must be 1 to 100".takeIf { limit !in 1..100 },
        "pin positions start at 1".takeIf { pins.any { it.position < 1 } },
    )
}
val RANKINGS = setOf("trending", "newest", "most_completed", "editorial")
data class Resolved(val titles: List<TitleRow>, val matching: Int, val matchingIsEstimate: Boolean)
@Serializable data class RailPreview(val matching: Int, val matchingIsEstimate: Boolean, val titles: List<TitleRow>)

@Serializable enum class Status {
    @SerialName("received") RECEIVED, @SerialName("processing") PROCESSING, @SerialName("failed") FAILED,
    @SerialName("in_review") IN_REVIEW, @SerialName("approved") APPROVED, @SerialName("rejected") REJECTED,
    @SerialName("published") PUBLISHED, @SerialName("unpublished") UNPUBLISHED, @SerialName("taken_down") TAKEN_DOWN;
    val wire: String get() = name.lowercase()
    companion object { fun parse(s: String) = entries.firstOrNull { it.wire == s } }
}

/** A title as administered: metadata plus where it is in the workflow and where it came from. */
@Serializable data class TitleRecord(val title: Title, val status: Status, val source: String, val updatedAt: String)
@Serializable data class Transition(val titleId: String, val from: Status?, val to: Status, val actor: String, val reason: String? = null, val ts: String)

/** Admin query (catalog-admin.yaml GET /admin/v1/titles). Sorts: updated, name, year, views30d, hook, completion. */
data class TitleQuery(
    val q: String? = null, val status: List<Status>? = null, val genre: String? = null, val type: String? = null,
    val sort: String = "updated", val limit: Int = 50, val cursor: String? = null,
)
val SORTS = setOf("updated", "name", "year", "views30d", "hook", "completion")

/** A row of fc-qoe-ingest's per-title rollup (qoe-ingest.yaml GET /v1/metrics/titles). */
@Serializable data class MetricRow(
    val titleId: String, val views: Int, val sessions: Int,
    val hook: Double? = null, val completion: Double? = null, val avgWatchedSec: Double? = null, val problemRate: Double? = null,
)
/** The read-model view the admin sees; avgViewed = watched seconds / the runtime held here. */
@Serializable data class TitleMetrics(
    val views30d: Int, val hook: Double? = null, val completion: Double? = null, val avgViewed: Double? = null,
    val problemRate: Double? = null, val updatedAt: String? = null,
)
@Serializable data class TitleRow(val title: Title, val status: Status, val source: String, val updatedAt: String, val metrics: TitleMetrics? = null)
@Serializable data class TitlePage(val items: List<TitleRow>, val nextCursor: String? = null, val total: Int, val totalIsEstimate: Boolean)
@Serializable data class Facets(val total: Int, val status: Map<String, Int>, val genres: Map<String, Int>)
