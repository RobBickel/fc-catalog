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
}
