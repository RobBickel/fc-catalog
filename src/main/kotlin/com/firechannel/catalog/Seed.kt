package com.firechannel.catalog

import kotlinx.serialization.json.Json

/**
 * Loads a catalog document (fc-contracts fixtures/home.json shape) as published titles from source `seed`.
 * Titles that already exist are left alone, so seeding is safe on every start. Returns how many titles were added.
 */
object Seed {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(store: CatalogStore, document: String): Int {
        val home = json.decodeFromString(Home.serializer(), document)
        var added = 0
        for (rail in home.rails) for (t in rail.titles) {
            if (store.get(t.id) != null) continue
            store.upsert(t, source = "seed")
            for (s in listOf(Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)) store.transition(t.id, s, "seed", null)
            added++
        }
        if (store.rails().isEmpty()) store.setRails(home.rails.map { RailDef(it.id, it.name, titleIds = it.titles.map { t -> t.id }) })
        return added
    }
}
