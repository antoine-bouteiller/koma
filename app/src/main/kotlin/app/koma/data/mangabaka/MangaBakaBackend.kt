package app.koma.data.mangabaka

import app.koma.AuthBrowser
import app.koma.SecretStore
import app.koma.data.Backend
import app.koma.data.BackendId
import app.koma.data.CursorPage
import app.koma.data.ExpiredCursorException
import app.koma.data.Feed
import app.koma.data.Filters
import app.koma.data.HttpException
import app.koma.data.Kind
import app.koma.data.ListChange
import app.koma.data.ListEntry
import app.koma.data.ListStatus
import app.koma.data.Media
import app.koma.data.MediaDetails
import app.koma.data.MediaRef
import app.koma.data.Paged
import app.koma.data.Publication
import app.koma.data.ReadEvent
import app.koma.data.ReadingDirection
import app.koma.data.Session
import app.koma.data.SignInResult
import app.koma.data.Tag
import app.koma.data.call
import app.koma.data.getText
import app.koma.data.json
import java.io.IOException
import java.net.URLEncoder
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private const val API = "https://api.mangabaka.org"
private const val BATCH_SIZE = 50
private const val PAGE_SIZE = 20

@Serializable
private class Title(
    val language: String,
    val title: String,
    @SerialName("is_primary") val primary: Boolean = true,
)

@Serializable
private class Cover(val x350: String? = null, val x250: String? = null, val raw: String? = null)

@Serializable
private class SeriesReply(
    val id: Long,
    val state: String = "active",
    @SerialName("merged_with") val mergedWith: Long? = null,
    val type: String = "",
    val titles: List<Title>? = null,
    val cover: Cover = Cover(),
    val rating: Double? = null,
    @SerialName("content_rating") val contentRating: String? = null,
)

@Serializable private class CoverSize(val x1: String? = null)

@Serializable private class RawCover(val url: String? = null)

@Serializable
private class SearchCover(
    val x350: CoverSize? = null,
    val x250: CoverSize? = null,
    val raw: RawCover? = null,
)

@Serializable
private class SearchSeries(
    val id: Long,
    val type: String = "",
    val title: String? = null,
    val titles: List<Title>? = null,
    val cover: SearchCover = SearchCover(),
    val rating: Double? = null,
    @SerialName("content_rating") val contentRating: String? = null,
)

@Serializable private class Next(val next: String? = null)

@Serializable private class SearchReply(val data: List<SearchSeries>, val pagination: Next)

@Serializable private class Recommended(val id: Long)

@Serializable
private class RecommendationsReply(
    val results: List<Recommended>,
    val pagination: Next,
    @SerialName("cold_start") val coldStart: Boolean = false,
)

@Serializable private class Batch(val data: List<SeriesReply>)

@Serializable private class Published(@SerialName("start_date") val startDate: String? = null)

@Serializable
private class RawTag(
    val id: Long,
    val name: String,
    @SerialName("is_genre") val genre: Boolean = false,
    val weight: String = "unweighted",
    @SerialName("is_spoiler") val spoiler: Boolean? = null,
)

@Serializable
private class FullSeries(
    val id: Long,
    val state: String = "active",
    @SerialName("merged_with") val mergedWith: Long? = null,
    val type: String = "",
    val titles: List<Title>? = null,
    val cover: Cover = Cover(),
    val authors: List<String>? = null,
    val status: String = "unknown",
    val published: Published = Published(),
    val rating: Double? = null,
    @SerialName("content_rating") val contentRating: String? = null,
    val description: String? = null,
    @SerialName("original_language") val originalLanguage: String? = null,
    @SerialName("total_chapters") val totalChapters: Double? = null,
    val tags: List<RawTag>? = null,
)

@Serializable private class OneSeries(val data: FullSeries)

@Serializable private class Language(val iso: String)

@Serializable private class Collection(val language: Language, val reading: String? = null)

@Serializable
private class CollectionPagination(
    val count: Double,
    val page: Double,
    val limit: Double,
    val next: String?,
    val previous: String?,
) {
    init {
        next?.toHttpUrl()
        previous?.toHttpUrl()
    }
}

@Serializable
private class Collections(val data: List<Collection>, val pagination: CollectionPagination)

@Serializable private class Pagination(val cursor: String = "", val more: Boolean = false)

@Serializable
private class RawChange(val type: String, val action: String, val current: JsonElement)

@Serializable
private class Entry(
    @SerialName("series_id") val seriesId: Long,
    val state: String = "",
    @SerialName("progress_chapter") val progress: Double? = null,
    val rating: Double? = null,
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable private class EntryReply(val data: Entry)

@Serializable private class Changes(val data: List<RawChange>, val pagination: Pagination)

@Serializable private class Progress(@SerialName("progress_chapter") val chapter: Double? = null)

@Serializable
private class RawEvent(
    val id: Long,
    @SerialName("series_id") val seriesId: Long,
    @SerialName("created_at") val createdAt: String? = null,
    val old: Progress = Progress(),
    val new: Progress = Progress(),
)

@Serializable private class Events(val data: List<RawEvent>, val pagination: Pagination)

@Serializable
private class Profile(
    @SerialName("preferred_username") val username: String? = null,
    val nickname: String? = null,
)

@Serializable private class ProfileReply(val data: Profile)

private val STATES =
    ListStatus.entries.associateBy {
        if (it == ListStatus.Planning) "plan_to_read" else it.name.lowercase()
    }

/** MangaBaka rates out of 100. Halving first keeps whole ratings exact before rounding. */
private fun outOfFive(rating: Double): Double = (rating / 2).roundToInt() / 10.0

private fun outOfHundred(score: Double): Int = (score * 20).roundToInt()

private val RANKS = mapOf("core" to 100, "defining" to 75, "recurrent" to 50, "incidental" to 25)

private fun stateOf(status: ListStatus): String = STATES.entries.first { it.value == status }.key

private fun kindOf(type: String): Kind =
    when (type) {
        "manga" -> Kind.Manga
        "manhwa" -> Kind.Manhwa
        "manhua" -> Kind.Manhua
        "oel" -> Kind.Oel
        "novel" -> Kind.Novel
        else -> Kind.Other
    }

private fun publicationOf(status: String): Publication =
    Publication.entries.find { it.name.lowercase() == status } ?: Publication.Unknown

private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

// The full schema also lists alternate titles, which the batch leaves out.
private fun titleOf(titles: List<Title>?): String {
    val primary = titles.orEmpty().filter { it.primary }
    return (primary.find { it.language == "en" } ?: primary.firstOrNull())?.title ?: ""
}

private fun coverOf(cover: Cover): String = cover.x350 ?: cover.x250 ?: cover.raw ?: ""

private fun adult(contentRating: String?): Boolean =
    contentRating == "erotica" || contentRating == "pornographic"

/** Reports a reply that cannot be read as the [IOException] every [Backend] member throws. */
private inline fun <T> readable(read: () -> T): T =
    try {
        read()
    } catch (e: IllegalArgumentException) {
        throw IOException("Unreadable reply.", e)
    } catch (e: DateTimeException) {
        throw IOException("Unreadable reply.", e)
    }

/** MangaBaka, signed in through [MangaBakaAuth]. */
class MangaBakaBackend(
    private val http: OkHttpClient,
    secrets: SecretStore,
    browser: AuthBrowser,
    private val clock: Clock,
) : Backend {
    private val auth = MangaBakaAuth(http, secrets, browser, clock)
    private val originalLanguages = ConcurrentHashMap<Long, String>()

    override val id = BackendId.MangaBaka
    override val name = "MangaBaka"
    override val sessions: StateFlow<Session> = auth.sessions

    override suspend fun signIn(): SignInResult = auth.signIn()

    override suspend fun signOut() = auth.signOut()

    override suspend fun userName(): String = readable {
        val profile = auth.get("$API/v1/my/profile", ProfileReply.serializer()).data
        profile.username ?: profile.nickname ?: ""
    }

    override suspend fun changes(cursor: String?): CursorPage<ListChange> = readable {
        val query = if (cursor.isNullOrEmpty()) "" else "&cursor=${encode(cursor)}"
        val body =
            try {
                auth.get("$API/v2/my/library/changes?limit=1000$query", Changes.serializer())
            } catch (e: HttpException) {
                if (e.status == 400 && query.isNotEmpty()) throw ExpiredCursorException()
                throw e
            }
        // Lists, unknown item kinds and unknown states are skipped, as the feed asks.
        val changes =
            body.data.mapNotNull { change ->
                if (change.type != "entry" || change.action !in setOf("delete", "upsert")) {
                    return@mapNotNull null
                }
                val entry = json.decodeFromJsonElement(Entry.serializer(), change.current)
                val ref = ref(entry.seriesId)
                if (change.action == "delete") return@mapNotNull ListChange.Removed(ref)
                val status = STATES[entry.state] ?: return@mapNotNull null
                val updatedAt =
                    entry.updatedAt.takeIf { it.isNotEmpty() }?.let { Instant.parse(it) }
                ListChange.Upsert(
                    ListEntry(
                        ref,
                        status,
                        entry.progress,
                        entry.rating?.let(::outOfFive),
                        updatedAt?.toEpochMilli() ?: 0,
                    )
                )
            }
        CursorPage(changes, body.pagination.cursor, body.pagination.more)
    }

    override suspend fun entry(ref: MediaRef): ListEntry? = readable {
        val entry =
            try {
                auth.get("$API/v1/my/library/${seriesId(ref)}", EntryReply.serializer()).data
            } catch (e: HttpException) {
                if (e.status == 404) return@readable null
                throw e
            }
        val status = STATES[entry.state] ?: return@readable null
        ListEntry(
            ref(entry.seriesId),
            status,
            entry.progress,
            entry.rating?.let(::outOfFive),
            entry.updatedAt.takeIf { it.isNotEmpty() }?.let { Instant.parse(it).toEpochMilli() }
                ?: 0,
        )
    }

    override suspend fun addEntry(
        ref: MediaRef,
        status: ListStatus,
        progress: Double?,
        score: Double?,
    ) = write("POST", ref, status, progress, score)

    override suspend fun updateEntry(
        ref: MediaRef,
        status: ListStatus?,
        progress: Double?,
        score: Double?,
    ) = write("PATCH", ref, status, progress, score)

    private suspend fun write(
        method: String,
        ref: MediaRef,
        status: ListStatus?,
        progress: Double?,
        score: Double?,
    ) = readable {
        val body = buildJsonObject {
            if (status != null) put("state", stateOf(status))
            if (progress != null) put("progress_chapter", progress)
            // MangaBaka stores a rating of 0 as none.
            if (score != null) put("rating", outOfHundred(score))
        }
        auth.send(method, "$API/v1/my/library/${seriesId(ref)}", body.toString())
    }

    override suspend fun readEvents(
        cursor: String?,
        since: Long?,
        limit: Int,
    ): CursorPage<ReadEvent> = readable {
        var query = "event_type=progress_update"
        if (since != null) query += "&created_at_lower=${Instant.ofEpochSecond(since / 1000)}"
        query += "&limit=$limit"
        if (!cursor.isNullOrEmpty()) query += "&cursor=${encode(cursor)}"
        val body = auth.get("$API/v2/my/library/events?$query", Events.serializer())
        // Undated events are dropped: they cannot be placed on a day.
        val events =
            body.data.mapNotNull { e ->
                val at = e.createdAt ?: return@mapNotNull null
                ReadEvent(
                    e.id.toString(),
                    ref(e.seriesId),
                    Instant.parse(at).toEpochMilli(),
                    e.old.chapter,
                    e.new.chapter,
                )
            }
        CursorPage(events, body.pagination.cursor, body.pagination.more)
    }

    /** Unauthenticated, so MangaBaka's CDN can answer. */
    override suspend fun media(refs: List<MediaRef>): List<Media> = readable {
        val ids = refs.filter { it.backend == id }.mapNotNull { it.id.toLongOrNull() }.distinct()
        ids.chunked(BATCH_SIZE).flatMap { chunk ->
            val body = http.getText("$API/v2/series/batch?" + chunk.joinToString("&") { "id=$it" })
            json.decodeFromString(Batch.serializer(), body).data.map {
                Media(
                    ref = ref(it.id),
                    title = titleOf(it.titles),
                    cover = coverOf(it.cover),
                    kind = kindOf(it.type),
                    score = it.rating?.let(::outOfFive),
                    adult = adult(it.contentRating),
                    longStrip = false,
                )
            }
        }
    }

    /** Unauthenticated, so MangaBaka's CDN can answer. */
    override suspend fun details(ref: MediaRef): MediaDetails = readable {
        val s =
            json
                .decodeFromString(
                    OneSeries.serializer(),
                    http.getText("$API/v2/series/${seriesId(ref)}?schema=full"),
                )
                .data
        originalLanguages[s.id] = s.originalLanguage.orEmpty()
        MediaDetails(
            media =
                Media(
                    ref = ref(s.id),
                    title = titleOf(s.titles),
                    cover = coverOf(s.cover),
                    kind = kindOf(s.type),
                    score = s.rating?.let(::outOfFive),
                    adult = adult(s.contentRating),
                    longStrip = s.tags.orEmpty().any { it.id == 93L },
                ),
            titles = s.titles.orEmpty().map { it.title }.distinct(),
            authors = s.authors.orEmpty(),
            publication = publicationOf(s.status),
            startYear = s.published.startDate?.take(4)?.toIntOrNull(),
            chapters = s.totalChapters,
            description = s.description.orEmpty().trim(),
            // A series carries dozens of tags; only genres and core ones describe it.
            tags =
                s.tags
                    .orEmpty()
                    .filter { it.genre || it.weight == "core" }
                    .map { Tag(it.name, it.genre, it.spoiler == true, RANKS[it.weight]) },
        )
    }

    override suspend fun readingDirection(ref: MediaRef): ReadingDirection? = readable {
        val seriesId = seriesId(ref)
        val originalLanguage by lazy {
            val cachedLanguage = originalLanguages[seriesId]
            if (cachedLanguage != null) cachedLanguage.takeIf { it.isNotEmpty() }
            else
                json
                    .decodeFromString(
                        OneSeries.serializer(),
                        http.getText("$API/v2/series/$seriesId?schema=full"),
                    )
                    .data
                    .originalLanguage
        }
        var url: String? = "$API/v1/series/$seriesId/collections"
        var first: Collection? = null
        var matching: Collection? = null
        while (url != null) {
            val page = json.decodeFromString(Collections.serializer(), http.getText(url))
            if (first == null) first = page.data.firstOrNull()
            matching = page.data.firstOrNull { it.language.iso == originalLanguage }
            if (matching != null || (first != null && originalLanguage == null)) break
            url = page.pagination.next
        }
        val collection = matching ?: first
        when (collection?.reading) {
            "ltr" -> ReadingDirection.Ltr
            "rtl" -> ReadingDirection.Rtl
            else -> null
        }
    }

    override suspend fun replacements(refs: List<MediaRef>): Map<MediaRef, MediaRef> = readable {
        val ids = refs.filter { it.backend == id }.map(::seriesId).distinct().sorted()
        val known =
            ids.chunked(BATCH_SIZE)
                .flatMap { chunk ->
                    val body =
                        http.getText("$API/v2/series/batch?" + chunk.joinToString("&") { "id=$it" })
                    json.decodeFromString(Batch.serializer(), body).data
                }
                .associate { it.id to (it.state to it.mergedWith) }
                .toMutableMap()
        val result = mutableMapOf<MediaRef, MediaRef>()
        for (original in ids) {
            var current = original
            val visited = linkedSetOf<Long>()
            while (true) {
                if (!visited.add(current)) throw IOException("Cyclic media replacement.")
                val series =
                    known[current]
                        ?: try {
                            val full =
                                json
                                    .decodeFromString(
                                        OneSeries.serializer(),
                                        http.getText("$API/v2/series/$current?schema=full"),
                                    )
                                    .data
                            if (full.id != current) throw IOException("Unexpected series id.")
                            (full.state to full.mergedWith).also { known[current] = it }
                        } catch (e: HttpException) {
                            if (e.status != 404 || current != original) throw e
                            break
                        }
                if (series.first != "merged") {
                    if (series.first != "active") {
                        if (current != original) throw IOException("Unavailable media replacement.")
                        break
                    }
                    for (old in visited.filter { it != current }) result[ref(old)] = ref(current)
                    break
                }
                current =
                    series.second?.takeIf { it > 0 }
                        ?: throw IOException("Missing media replacement.")
            }
        }
        result
    }

    override suspend fun search(query: String, filters: Filters, page: Int): Paged<Media> =
        publicPage(filters, page) { addQueryParameter("q", query) }

    override suspend fun discover(feed: Feed, filters: Filters, page: Int): Paged<Media>? =
        when (feed) {
            Feed.Trending ->
                publicPage(filters, page) { addQueryParameter("sort_by", "trending_7d") }
            Feed.Top -> publicPage(filters, page) { addQueryParameter("sort_by", "score_desc") }
            Feed.Popular ->
                publicPage(filters, page) { addQueryParameter("sort_by", "popularity_desc") }
            Feed.ForMe -> forMe(filters, page)
        }

    private fun HttpUrl.Builder.paged(filters: Filters, page: Int): HttpUrl.Builder = apply {
        addQueryParameter("page", page.toString())
        addQueryParameter("limit", PAGE_SIZE.toString())
        addQueryParameter("type_not", "novel")
        filters.kinds?.forEach { addQueryParameter("type", it.name.lowercase()) }
        if (!filters.adult) {
            addQueryParameter("not_content_rating", "erotica")
            addQueryParameter("not_content_rating", "pornographic")
        }
    }

    /** Unauthenticated, so MangaBaka's CDN can answer. */
    private suspend fun publicPage(
        filters: Filters,
        page: Int,
        start: HttpUrl.Builder.() -> Unit,
    ): Paged<Media> = readable {
        val url =
            "$API/v1/series/search"
                .toHttpUrl()
                .newBuilder()
                .apply(start)
                .paged(filters, page)
                .build()
        val reply = json.decodeFromString(SearchReply.serializer(), limited(url.toString()))
        Paged(
            reply.data.map {
                Media(
                    ref = ref(it.id),
                    title = titleOf(it.titles).ifEmpty { it.title.orEmpty() },
                    cover = it.cover.x350?.x1 ?: it.cover.x250?.x1 ?: it.cover.raw?.url ?: "",
                    kind = kindOf(it.type),
                    score = it.rating?.let(::outOfFive),
                    adult = adult(it.contentRating),
                    longStrip = false,
                )
            },
            reply.pagination.next != null,
        )
    }

    /** A public GET that waits out one 429 that names its `Retry-After`. */
    private suspend fun limited(url: String): String {
        val request = Request.Builder().url(url).build()
        var retried = false
        while (true) {
            val (status, body, wait) =
                http.call(request) { Triple(it.code, it.body.string(), it.header("Retry-After")) }
            if (status in 200..299) return body
            val delayMillis = retryAfterMillis(wait, clock)
            if (status != 429 || retried || delayMillis == null) throw HttpException(status)
            retried = true
            delay(delayMillis)
        }
    }

    private suspend fun forMe(filters: Filters, page: Int): Paged<Media> = readable {
        val url = "$API/v1/my/series/recommendations".toHttpUrl().newBuilder().paged(filters, page)
        currentCoroutineContext().ensureActive()
        val session = auth.requireSession()
        val reply =
            auth.getRecommendationPage(
                url.build().toString(),
                RecommendationsReply.serializer(),
                session,
            )
        currentCoroutineContext().ensureActive()
        auth.requireSession(session)
        if (reply.coldStart) return@readable Paged(emptyList(), false)
        val found = media(reply.results.map { ref(it.id) }).associateBy { it.ref }
        Paged(reply.results.mapNotNull { found[ref(it.id)] }, reply.pagination.next != null)
    }

    private fun ref(seriesId: Long) = MediaRef(id, seriesId.toString())

    private fun seriesId(ref: MediaRef): Long =
        ref.id.toLongOrNull()?.takeIf { ref.backend == id }
            ?: throw IOException("Not a MangaBaka series: $ref")
}
