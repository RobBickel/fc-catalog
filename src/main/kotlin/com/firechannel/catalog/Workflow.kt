package com.firechannel.catalog

import com.firechannel.catalog.Status.*

/**
 * docs/architecture.md §6.2. One workflow for every source; a source's policy only decides which gates are automatic.
 *   received → processing → in_review → approved → published ⇄ unpublished
 *                  ↘ failed ↺          ↘ rejected ↺            ↘ taken_down → published (restored)
 */
object Workflow {
    private val next = mapOf(
        RECEIVED to setOf(PROCESSING),
        PROCESSING to setOf(IN_REVIEW, FAILED),
        FAILED to setOf(PROCESSING),
        IN_REVIEW to setOf(APPROVED, REJECTED),
        REJECTED to setOf(IN_REVIEW),
        APPROVED to setOf(PUBLISHED),
        PUBLISHED to setOf(UNPUBLISHED, TAKEN_DOWN),
        UNPUBLISHED to setOf(PUBLISHED),
        TAKEN_DOWN to setOf(PUBLISHED),
    )

    fun allows(from: Status, to: Status) = to in (next[from] ?: emptySet())

    /** The gates an auto-publish source passes after processing, each recorded as its own transition. */
    fun autoPublish(from: Status): List<Status> = when (from) {
        PROCESSING -> listOf(IN_REVIEW, APPROVED, PUBLISHED)
        IN_REVIEW -> listOf(APPROVED, PUBLISHED)
        APPROVED -> listOf(PUBLISHED)
        else -> emptyList()
    }
}
