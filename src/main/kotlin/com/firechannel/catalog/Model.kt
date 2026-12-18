package com.firechannel.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/** Matches fc-contracts openapi/catalog.yaml (Title, Stream, Artwork, Rail, Home). */
@Serializable data class Drm(val scheme: String, val licenseUrl: String? = null)
@Serializable data class Stream(val url: String, val format: String, val drm: Drm? = null)
@Serializable data class Artwork(val thumbnail: String, val backdrop: String, val credit: String? = null)
@Serializable data class Title(
    val id: String, val name: String, val synopsis: String, val year: Int, val durationSec: Int, val accent: String,
    val stream: Stream? = null, val artwork: Artwork? = null,
    val type: String? = null, val genres: List<String> = emptyList(),
    // Series and episodes (architecture §6.1c), and availability windows.
    val seriesId: String? = null, val season: Int? = null, val episode: Int? = null,
    val availableFrom: String? = null, val availableUntil: String? = null,
    /** Series only, computed by the catalog from its live episodes; never stored. */
    val series: SeriesSummary? = null,
) {
    val kind: String get() = type ?: "movie"
    val from: Instant? get() = availableFrom?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val until: Instant? get() = availableUntil?.let { runCatching { Instant.parse(it) }.getOrNull() }

    /** Why this title can't be saved as it stands (checks that need other titles are the store's). */
    fun problems(): List<String> = listOfNotNull(
        "id must be lowercase letters, digits and dashes".takeIf { !Regex("^[a-z0-9-]+$").matches(id) },
        "type must be one of $TYPES".takeIf { kind !in TYPES },
        "a $kind needs a stream (only a series has none)".takeIf { kind != "series" && stream == null },
        "an episode needs seriesId, season and episode".takeIf { kind == "episode" && (seriesId == null || season == null || episode == null) },
        "season starts at 0 (specials), episode at 1".takeIf { (season != null && season < 0) || (episode != null && episode < 1) },
        "only episodes belong to a series".takeIf { kind != "episode" && seriesId != null },
        "availableFrom and availableUntil are ISO-8601 timestamps".takeIf { (availableFrom != null && from == null) || (availableUntil != null && until == null) },
        "availableUntil must be after availableFrom".takeIf { from != null && until != null && !until!!.isAfter(from) },
    )
}
val TYPES = setOf("movie", "series", "episode", "short", "clip", "live")
/** A series with a release in this window, or one announced, is airing. */
val AIRING_WINDOW: Duration = Duration.ofDays(90)

@Serializable data class SeriesSummary(val airing: Boolean, val seasonCount: Int, val episodeCount: Int, val lastReleasedAt: String? = null, val nextReleaseAt: String? = null)
@Serializable data class SeasonInfo(val season: Int, val episodeCount: Int)
@Serializable data class SeriesPage(val series: Title, val seasons: List<SeasonInfo>)
@Serializable data class Season(val seriesId: String, val season: Int, val episodes: List<Title>)

class InvalidTitle(message: String) : RuntimeException(message)
class DuplicateEpisode(message: String) : RuntimeException(message)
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
@Serializable data class TitleRecord(val title: Title, val status: Status, val source: String, val updatedAt: String, val scheduled: Boolean = false)
@Serializable data class Transition(val titleId: String, val from: Status?, val to: Status, val actor: String, val reason: String? = null, val ts: String)

/** Admin query (catalog-admin.yaml GET /admin/v1/titles). Sorts: updated, name, year, views30d, hook, completion, episode. */
data class TitleQuery(
    val q: String? = null, val status: List<Status>? = null, val genre: String? = null, val types: List<String>? = null,
    val sort: String = "updated", val limit: Int = 50, val cursor: String? = null, val seriesId: String? = null, val season: Int? = null,
)
/** A season as the admin sees it: every episode, by release state (catalog-admin.yaml GET /admin/v1/series/{id}/seasons). */
@Serializable data class AdminSeason(val season: Int, val episodes: Int, val released: Int, val scheduled: Int)
val SORTS = setOf("updated", "name", "year", "views30d", "hook", "completion", "episode")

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
@Serializable data class TitleRow(val title: Title, val status: Status, val source: String, val updatedAt: String, val metrics: TitleMetrics? = null, val scheduled: Boolean = false)
@Serializable data class TitlePage(val items: List<TitleRow>, val nextCursor: String? = null, val total: Int, val totalIsEstimate: Boolean)
@Serializable data class Facets(val total: Int, val status: Map<String, Int>, val genres: Map<String, Int>)
