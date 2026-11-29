package app.koma.data

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingState
import androidx.paging.RemoteMediator
import app.cash.sqldelight.paging3.QueryPagingSource
import app.koma.data.db.History_row
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val CURSOR = "history_cursor"
private const val END = "history_end"
private const val SEEN_AT = "reads_seen_at"
private const val SEEN_IDS = "reads_seen_ids"
private const val OLDER_EDGE = "history_older_edge"
// The feed's boundaries need not match the display's id sort when timestamps tie.
private const val HEAD = "history_head"
private const val TAIL = "history_tail"
private const val NEWER_WALK = "reads_newer_walk"
private const val PAGE = 50
// Leave a local boundary after a full backend page so Paging waits for viewport demand.
private const val LOCAL_PAGE = 20

/** A chapter read raises progress; a lowered or volume-only progress is not a read. */
internal fun isRead(from: Double?, to: Double?): Boolean = to != null && to > (from ?: 0.0)

/** A run of reads of [media], from chapter [from] to [to]; [at] is its newest time in epoch ms. */
data class Read(
    val id: String,
    val media: Media,
    val at: Long,
    val from: Double?,
    val to: Double,
    val local: Boolean,
)

// `since` includes the watermark itself. IDs are opaque, including those hidden inside a run.
@Serializable private data class Edge(val at: Long, val ids: Set<String>)

// Newer pages arrive newest-first. Keep both sides of the gap until the walk closes it.
@Serializable
private data class NewerWalk(
    val since: Edge,
    val oldHead: String?,
    val cursor: String? = null,
    val newTail: String? = null,
)

/** The signed-in person's reading history, newest first. */
@OptIn(ExperimentalPagingApi::class)
class HistoryRepository(
    private val store: Store,
    private val backend: Backend,
    private val media: MediaRepository,
    private val zone: () -> ZoneId,
    private val work: CoroutineDispatcher,
) {
    private val syncing = Mutex()
    private val name = backend.id.name

    fun history(): Flow<PagingData<Read>> =
        Pager(
                PagingConfig(
                    pageSize = LOCAL_PAGE,
                    initialLoadSize = LOCAL_PAGE,
                    prefetchDistance = 2,
                    enablePlaceholders = false,
                    maxSize = LOCAL_PAGE * 3,
                ),
                remoteMediator = HistoryMediator(store.generation),
            ) {
                store.read {
                    QueryPagingSource(
                        historyRowQueries.count(name),
                        this,
                        work,
                        { limit, offset ->
                            historyRowQueries.page(name, limit, offset) {
                                runId,
                                at,
                                from,
                                to,
                                local,
                                backend,
                                id,
                                title,
                                cover,
                                kind,
                                score,
                                adult,
                                longStrip ->
                                Read(
                                    runId,
                                    mediaOf(
                                        backend,
                                        id,
                                        title,
                                        cover,
                                        kind,
                                        score,
                                        adult,
                                        longStrip,
                                    ),
                                    at,
                                    from,
                                    to,
                                    local != 0L,
                                )
                            }
                        },
                    )
                }
            }
            .flow

    private inner class HistoryMediator(private val generation: Int) : RemoteMediator<Int, Read>() {
        private var initialRefresh = false

        override suspend fun initialize(): InitializeAction =
            withContext(work) {
                initialRefresh = !hasStoredHistory()
                if (initialRefresh) InitializeAction.LAUNCH_INITIAL_REFRESH
                else InitializeAction.SKIP_INITIAL_REFRESH
            }

        override suspend fun load(
            loadType: LoadType,
            state: PagingState<Int, Read>,
        ): MediatorResult =
            withContext(work) {
                try {
                    syncing.withLock {
                        val end =
                            when {
                                !active(generation) || loadType == LoadType.PREPEND -> true
                                loadType == LoadType.APPEND ->
                                    if (atStoredBoundary(state)) readOlder(generation) else false
                                else -> {
                                    val justInitialized = initialRefresh
                                    initialRefresh = false
                                    // A library sync may have loaded History while we waited for
                                    // it.
                                    if (justInitialized && hasStoredHistory())
                                        store.meta(END) != null
                                    else refresh(generation)
                                }
                            }
                        MediatorResult.Success(endOfPaginationReached = end)
                    }
                } catch (e: IOException) {
                    MediatorResult.Error(e)
                }
            }
    }

    private fun atStoredBoundary(state: PagingState<Int, Read>): Boolean {
        // Paging can queue APPEND against an empty source while REFRESH is still fetching.
        // Leave APPEND enabled, but wait for the invalidated source to reach the new boundary.
        val loadedThrough = state.pages.lastOrNull()?.let { it.itemsBefore.toLong() + it.data.size }
        return store.read { historyRowQueries.count(name).executeAsOne() == (loadedThrough ?: 0L) }
    }

    private fun hasStoredHistory(): Boolean =
        store.meta(CURSOR) != null ||
            store.read { historyRowQueries.count(name).executeAsOne() > 0L }

    private fun active(generation: Int): Boolean =
        store.generation == generation && backend.sessions.value.signedIn

    /** Walks all events at or after the newest observed timestamp, or initializes History. */
    suspend fun syncNewer() {
        val generation = store.generation
        withContext(work) {
            syncing.withLock {
                if (!active(generation)) return@withLock
                val seen = seen()
                if (store.meta(CURSOR) == null || seen == null)
                    refresh(generation, reconcile = true)
                else syncNewer(generation, seen)
            }
        }
    }

    private suspend fun syncNewer(generation: Int, seen: Edge) {
        var walk =
            store.meta(NEWER_WALK)?.let { json.decodeFromString<NewerWalk>(it) }
                ?: NewerWalk(seen, store.meta(HEAD))
        while (active(generation)) {
            val page = backend.readEvents(walk.cursor, since = walk.since.at, limit = 250)
            val items = page.items.distinctBy { it.id }.filter { it.at >= walk.since.at }
            val olderEdge = olderEdge()
            val sinceIds =
                walk.since.ids + olderEdge?.takeIf { it.at == walk.since.at }?.ids.orEmpty()
            val fresh = items.filterNot { it.at == walk.since.at && it.id in sinceIds }
            val reads = fresh.filter { isRead(it.from, it.to) }
            cache(reads)
            val watermark = seen().record(items, newest = true)
            val next =
                walk.copy(
                    since = walk.since.copy(ids = sinceIds + items.idsAt(walk.since.at)),
                    cursor = page.cursor,
                )
            if (
                !store.write(generation) {
                    val newTail = storeRuns(remoteRun(walk.newTail), reads)
                    if (walk.newTail == null)
                        reads.firstOrNull()?.let { metaQueries.put(HEAD, it.id) }
                    // An inclusive replay can already cover a run queued since the last sync.
                    reconcileLocal(items)
                    putSeen(watermark)
                    olderEdge?.let { putOlderEdge(it.copy(ids = it.ids + items.idsAt(it.at))) }
                    if (page.more) {
                        metaQueries.put(
                            NEWER_WALK,
                            json.encodeToString(next.copy(newTail = newTail?.id)),
                        )
                    } else {
                        val oldHead = remoteRun(walk.oldHead)
                        if (newTail != null) {
                            if (oldHead != null && newTail.joins(oldHead)) {
                                put(newTail.extend(oldHead))
                                historyRowQueries.removeRemoteRun(name, oldHead.id)
                                if (store.meta(TAIL) == oldHead.id)
                                    metaQueries.put(TAIL, newTail.id)
                            }
                            if (store.meta(TAIL) == null) metaQueries.put(TAIL, newTail.id)
                        }
                        metaQueries.remove(listOf(NEWER_WALK))
                    }
                }
            )
                return
            if (!page.more) return
            walk = json.decodeFromString(store.meta(NEWER_WALK) ?: return)
        }
    }

    /**
     * Do not change the visible history or its cursor until there is a read or a successful end.
     */
    private suspend fun refresh(generation: Int, reconcile: Boolean = false): Boolean {
        var cursor: String? = null
        var watermark = seen()
        var olderEdge: Edge? = null
        while (active(generation)) {
            val page = backend.readEvents(cursor, since = null, limit = PAGE)
            val items = page.items.distinctBy { it.id }
            val reads = items.filter { isRead(it.from, it.to) }
            watermark = watermark.record(items, newest = true)
            olderEdge = olderEdge.record(items, newest = false)
            if (reads.isNotEmpty() || !page.more) {
                cache(reads)
                val applied =
                    store.write(generation) {
                        historyRowQueries.replaceRemote(name)
                        val tail = storeRuns(null, reads)
                        if (tail == null) metaQueries.remove(listOf(HEAD, TAIL))
                        else {
                            metaQueries.put(HEAD, reads.first().id)
                            metaQueries.put(TAIL, tail.id)
                        }
                        if (reconcile) reconcileLocal(reads)
                        putSeen(watermark)
                        putOlderEdge(olderEdge)
                        checkpoint(page)
                        metaQueries.remove(listOf(NEWER_WALK))
                    }
                return !applied || !page.more
            }
            cursor = page.cursor
        }
        return true
    }

    private suspend fun readOlder(generation: Int): Boolean {
        while (active(generation) && store.meta(END) == null) {
            val cursor = store.meta(CURSOR) ?: return true
            val page = backend.readEvents(cursor, since = null, limit = PAGE)
            val items = page.items.distinctBy { it.id }
            val edge = olderEdge()
            val reads = items.filter {
                isRead(it.from, it.to) && !(it.at == edge?.at && it.id in edge.ids)
            }
            cache(reads)
            val applied =
                store.write(generation) {
                    val tail = storeRuns(remoteRun(store.meta(TAIL)), reads)
                    if (tail != null) metaQueries.put(TAIL, tail.id)
                    putSeen(seen().record(items, newest = true))
                    putOlderEdge(edge.record(items, newest = false))
                    checkpoint(page)
                }
            if (!applied || !page.more) return true
            if (reads.isNotEmpty()) return false
        }
        return true
    }

    private fun KomaDatabase.reconcileLocal(items: List<ReadEvent>) {
        for (event in items) {
            if (!isRead(event.from, event.to)) continue
            val ref = canonical(event.ref)
            historyRowQueries.dropLocal(ref.backend.name, ref.id, event.to!!)
        }
    }

    private suspend fun cache(reads: List<ReadEvent>) {
        if (reads.isNotEmpty()) media.cache(reads.map { it.ref })
    }

    private fun KomaDatabase.checkpoint(page: CursorPage<ReadEvent>) {
        metaQueries.put(CURSOR, page.cursor)
        if (page.more) metaQueries.remove(listOf(END)) else metaQueries.put(END, "1")
    }

    private fun seen(): Edge? =
        store.meta(SEEN_AT)?.toLong()?.let { at ->
            Edge(at, store.meta(SEEN_IDS)?.let { json.decodeFromString<Set<String>>(it) }.orEmpty())
        }

    private fun olderEdge(): Edge? = store.meta(OLDER_EDGE)?.let { json.decodeFromString<Edge>(it) }

    private fun KomaDatabase.putSeen(edge: Edge?) {
        if (edge == null) return
        metaQueries.put(SEEN_AT, edge.at.toString())
        metaQueries.put(SEEN_IDS, json.encodeToString(edge.ids))
    }

    private fun KomaDatabase.putOlderEdge(edge: Edge?) {
        if (edge == null) metaQueries.remove(listOf(OLDER_EDGE))
        else metaQueries.put(OLDER_EDGE, json.encodeToString(edge))
    }

    private fun Edge?.record(items: List<ReadEvent>, newest: Boolean): Edge? {
        val at =
            (if (newest) items.maxOfOrNull { it.at } else items.minOfOrNull { it.at })
                ?: return this
        return when {
            this == null -> Edge(at, items.idsAt(at))
            this.at == at -> copy(ids = ids + items.idsAt(at))
            if (newest) at > this.at else at < this.at -> Edge(at, items.idsAt(at))
            else -> this
        }
    }

    private fun List<ReadEvent>.idsAt(at: Long): Set<String> =
        filter { it.at == at }.mapTo(mutableSetOf()) { it.id }

    private fun KomaDatabase.remoteRun(id: String?): History_row? = id?.let {
        historyRowQueries.remoteRun(name, it).executeAsOneOrNull()
    }

    private fun KomaDatabase.storeRuns(
        boundary: History_row?,
        reads: List<ReadEvent>,
    ): History_row? {
        if (reads.isEmpty()) return boundary
        val zone = zone()
        var run = boundary
        for (event in reads) {
            val ref = canonical(event.ref)
            titleActivityQueries.ensure(ref.backend.name, ref.id)
            titleActivityQueries.raiseRead(event.at, ref.backend.name, ref.id)
            val day = Instant.ofEpochMilli(event.at).atZone(zone).toLocalDate().toString()
            val next =
                History_row(
                    ref.backend.name,
                    event.id,
                    ref.id,
                    day,
                    event.at,
                    event.at,
                    event.from,
                    event.to!!,
                    0,
                )
            run =
                if (run != null && run.joins(next)) run.extend(next)
                else {
                    if (run != null && run != boundary) put(run)
                    next
                }
        }
        // Even an identical span must invalidate Paging after the remote cursor advanced.
        if (run != null) put(run)
        return run
    }

    private fun History_row.joins(older: History_row): Boolean =
        backend == older.backend && media_id == older.media_id && day == older.day

    private fun History_row.extend(older: History_row): History_row =
        copy(oldest_at = older.oldest_at, from_chapter = older.from_chapter)

    private fun KomaDatabase.put(run: History_row) =
        historyRowQueries.put(
            run.backend,
            run.id,
            run.media_id,
            run.day,
            run.newest_at,
            run.oldest_at,
            run.from_chapter,
            run.to_chapter,
            run.local,
        )
}
