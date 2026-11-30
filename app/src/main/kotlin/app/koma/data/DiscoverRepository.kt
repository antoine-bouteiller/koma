package app.koma.data

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.koma.PreferenceStore
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val HIDE_ADULT = "discover.hideAdult"
private const val FRESH_MS = 15 * 60_000L
private const val PAGE_SIZE = 20
private const val MAX_ITEMS = 5 * PAGE_SIZE

/** Who may see For Me: it changes at every sign-in and sign-out. */
internal data class RecommendationSession(val signedIn: Boolean, val generation: Int)

internal data class DiscoverItem(val key: String, val media: Media)

/**
 * What Discover shows: feed previews and lists, and search. Every request sends the adult setting.
 * Public feed pages are cached for offline use; For Me and search never are.
 */
internal class DiscoverRepository(
    private val store: Store,
    private val backend: Backend,
    private val preferences: PreferenceStore,
    private val clock: Clock,
    private val work: CoroutineDispatcher,
) {
    private val hiding = MutableStateFlow(preferences.get(HIDE_ADULT) != "false")

    /** On by default; stays on the device across sign-outs. */
    val hideAdult: StateFlow<Boolean> = hiding.asStateFlow()

    val currentSession: RecommendationSession
        get() = RecommendationSession(backend.sessions.value.signedIn, store.generation)

    /** Changes when For Me's replies must be dropped and asked for again. */
    val session: Flow<RecommendationSession> =
        combine(backend.sessions, store.generations) { session, generation ->
                RecommendationSession(session.signedIn, generation)
            }
            .distinctUntilChanged()

    fun setHideAdult(value: Boolean) {
        preferences.set(HIDE_ADULT, value.toString())
        hiding.value = value
    }

    /**
     * The first page of [feed], or null when the row is hidden: the backend has no such feed, or
     * For Me is empty, signed out or ended mid-request. Throws an [IOException] when the request
     * failed and there is no cached page to show instead.
     */
    suspend fun preview(feed: Feed, kinds: Set<Kind>?): Paged<Media>? =
        withContext(work) {
            val filters = Filters(kinds, !hiding.value)
            if (feed == Feed.ForMe) {
                forMe(filters, 1, store.generation)?.takeUnless { it.items.isEmpty() }
            } else publicPage(feed, filters, 1)
        }

    /**
     * The pages of [feed]; starts over when the adult setting or, for For Me, the session changes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun feed(feed: Feed, kinds: Set<Kind>?): Flow<PagingData<DiscoverItem>> =
        combine(hiding, if (feed == Feed.ForMe) session else flowOf(null), ::Pair).flatMapLatest {
            (hideAdult, account) ->
            val filters = Filters(kinds, !hideAdult)
            when {
                account == null -> pager { publicPage(feed, filters, it) }
                !account.signedIn -> pager { null }
                else -> pager { forMe(filters, it, account.generation) }
            }
        }

    /** Results are not cached. Starts over when the adult setting changes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun search(query: String, kinds: Set<Kind>?): Flow<PagingData<DiscoverItem>> =
        hiding.flatMapLatest { adult ->
            pager { page -> backend.search(query, Filters(kinds, !adult), page) }
        }

    private fun pager(load: suspend (Int) -> Paged<Media>?): Flow<PagingData<DiscoverItem>> =
        Pager(
                PagingConfig(
                    pageSize = PAGE_SIZE,
                    prefetchDistance = 4,
                    initialLoadSize = PAGE_SIZE,
                    maxSize = MAX_ITEMS,
                    enablePlaceholders = false,
                ),
                initialKey = 1,
            ) {
                object : PagingSource<Int, DiscoverItem>() {
                    override fun getRefreshKey(state: PagingState<Int, DiscoverItem>): Int? = null

                    override suspend fun load(
                        params: LoadParams<Int>
                    ): LoadResult<Int, DiscoverItem> =
                        withContext(work) {
                            val page = params.key ?: 1
                            try {
                                val loaded = load(page) ?: Paged(emptyList(), false)
                                LoadResult.Page(
                                    data =
                                        loaded.items.mapIndexed { index, media ->
                                            DiscoverItem("$page:$index", media)
                                        },
                                    prevKey = if (page > 1) page - 1 else null,
                                    nextKey = if (loaded.hasNext) page + 1 else null,
                                )
                            } catch (e: IOException) {
                                LoadResult.Error(e)
                            }
                        }
                }
            }
            .flow

    private suspend fun forMe(filters: Filters, page: Int, generation: Int): Paged<Media>? {
        fun live() = generation == store.generation && backend.sessions.value.signedIn
        if (!live()) return null
        val found =
            try {
                backend.discover(Feed.ForMe, filters, page)
            } catch (e: IOException) {
                if (live()) throw e
                return null
            }
        return found?.takeIf { live() }
    }

    private suspend fun publicPage(feed: Feed, filters: Filters, page: Int): Paged<Media>? {
        val key = key(feed, filters, page)
        val cached = cached(key)
        if (cached != null && clock.millis() - cached.second in 0 until FRESH_MS)
            return cached.first
        val found =
            try {
                backend.discover(feed, filters, page)
            } catch (e: IOException) {
                return cached?.first ?: throw e
            }
        if (found != null) {
            val json = Json.encodeToString(Paged.serializer(Media.serializer()), found)
            val at = clock.millis()
            store.write { cacheQueries.put(key, json, at) }
        }
        return found
    }

    private fun cached(key: String): Pair<Paged<Media>, Long>? =
        store
            .read { cacheQueries.page(key).executeAsOneOrNull() }
            ?.let {
                try {
                    Json.decodeFromString(Paged.serializer(Media.serializer()), it.json) to
                        it.fetched_at
                } catch (_: SerializationException) {
                    null
                }
            }

    private fun key(feed: Feed, filters: Filters, page: Int): String {
        val kinds = filters.kinds?.map { it.name }?.sorted()?.joinToString(",") ?: "*"
        return "${backend.id.name}|${feed.name}|$page|adult=${filters.adult}|$kinds"
    }
}
