package app.koma.title

import androidx.annotation.DrawableRes
import app.koma.R
import app.koma.data.Binding
import app.koma.data.Candidate
import app.koma.data.ChapterDownloadProgress
import app.koma.data.DownloadEntry
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.DownloadStatus
import app.koma.data.ListEntry
import app.koma.data.Media
import app.koma.data.MediaDetails
import app.koma.data.Publication
import app.koma.data.SavedPage
import app.koma.data.Tag
import app.koma.data.chapterNumber
import app.koma.data.isChapterRead
import app.koma.data.withoutOutdatedParts
import app.koma.ui.LIBRARY_STATUSES
import app.koma.ui.LibraryStatus
import app.koma.ui.formatRecentDay
import eu.kanade.tachiyomi.source.model.SChapter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.round

/** The user's rating of a title in the library. */
data class Rating(
    /** From 0 to 5; 0 when unrated. */
    val score: Double,
    /** As "4.5", or "Rate" when unrated. */
    val label: String,
    @DrawableRes val icon: Int,
)

/** What the title screen writes to the library. */
enum class Change {
    Status,
    Rating,
}

/** The title screen. */
data class TitleState(
    val title: String,
    val cover: String,
    /** Null when the title is not in the library. */
    val status: LibraryStatus?,
    /** Null when the title is not in the library. */
    val rating: Rating?,
    /** Why the last change was not saved. */
    val saveError: String?,
    val about: About,
    val ready: Boolean,
    val seed: Int?,
    /** Null when Koma lists no source. */
    val chapters: Chapters? = null,
    /** Whether the chapters are being asked for again while the current ones show. */
    val refreshing: Boolean = false,
    /** The scanlators the bound chapters name; empty offers no filter. */
    val scanlators: List<Scanlator> = emptyList(),
)

/** A scanlator of the bound chapters, and whether its chapters show. */
data class Scanlator(val name: String, val shown: Boolean)

/** Where the title's chapters come from, and what they are. */
sealed interface Chapters {
    data object Loading : Chapters

    data object Failed : Chapters

    /** No source manga is bound: the user picks one of [candidates], or [cancel]s a change. */
    data class Picking(val note: String, val candidates: List<Pick>, val cancel: Boolean) : Chapters

    data class Bound(
        val chapters: List<ChapterRow>,
        /** Whether another source could replace this one. */
        val changeable: Boolean,
        /** Shown in place of an empty list. */
        val note: String?,
        /** The source manga the chapters belong to; their downloads are keyed by it. */
        val binding: Binding? = null,
    ) : Chapters
}

data class ChapterRow(
    val key: String,
    val name: String,
    val scanlator: String?,
    /** Null when the source gives the chapter no number. */
    val number: Double?,
    /** Whether the user's progress covers it. */
    val read: Boolean = false,
    /** When the source says it was uploaded (epoch ms); 0 when it does not say. */
    val uploaded: Long = 0,
    /** [uploaded]'s day, as [formatRecentDay] says it; null when unknown. */
    val date: String? = null,
    /** The page, from 0, the user left it at; null unless it is the next chapter to read. */
    val page: Int? = null,
    /** The state of this chapter's offline copy. */
    val download: DownloadStatus = DownloadStatus.NotDownloaded,
    /** From 0 to 1 while [download] is downloading; null before the page list is known. */
    val downloadFraction: Float? = null,
)

/** A source manga the title can be bound to. */
data class Pick(val key: String, val source: String, val title: String)

fun chapterRow(chapter: SChapter) =
    ChapterRow(
        chapter.url,
        chapter.name,
        chapter.scanlator,
        number(chapter),
        uploaded = chapter.date_upload,
    )

fun number(chapter: SChapter): Double? = chapterNumber(chapter.chapter_number)

/** [chapters] with each chapter [progress] reaches marked read; one without a number never is. */
fun readChapters(chapters: Chapters?, progress: Double?): Chapters? =
    if (chapters !is Chapters.Bound) chapters
    else
        chapters.copy(
            chapters =
                chapters.chapters.map { row ->
                    row.copy(read = isChapterRead(row.number, progress))
                }
        )

/**
 * The next chapter to read: the first unread numbered row from the bottom, as `nextChapter` picks
 * it in the reader.
 */
fun nextChapter(chapters: Chapters?): ChapterRow? =
    (chapters as? Chapters.Bound)?.chapters?.lastOrNull { it.number != null && !it.read }

/**
 * Whether opening [row] skips past [next], the next chapter to read: it is numbered above it, so
 * unread. Another scanlator's copy of [next] does not skip.
 */
fun skipsAhead(row: ChapterRow, next: ChapterRow?): Boolean {
    val number = row.number ?: return false
    val nextNumber = next?.number ?: return false
    return number > nextNumber
}

/**
 * [chapters] with each row's offline state from the [downloads] of its own source manga, and the
 * active transfer's [progress].
 */
fun downloadedChapters(
    chapters: Chapters?,
    downloads: List<DownloadEntry>,
    progress: ChapterDownloadProgress?,
): Chapters? {
    if (chapters !is Chapters.Bound) return chapters
    val binding = chapters.binding ?: return chapters
    val states = downloads.associate { it.request.key to it.status }
    return chapters.copy(
        chapters =
            chapters.chapters.map {
                val key = DownloadKey(binding, it.key)
                val status = states[key] ?: DownloadStatus.NotDownloaded
                val current = progress?.takeIf { p ->
                    status == DownloadStatus.Downloading && p.request.key == key
                }
                it.copy(
                    download = status,
                    downloadFraction =
                        current?.let { c ->
                            c.totalPages
                                ?.takeIf { t -> t > 0 }
                                ?.let { t -> c.storedPages / t.toFloat() }
                        },
                )
            }
    )
}

/**
 * The shown chapters the user has not read, in reading order (bottom to top), cut to the first
 * [limit] or all of them. Chapters already downloaded or waiting still count toward the limit.
 */
fun downloadTargets(chapters: Chapters?, limit: Int?): List<ChapterRow> {
    val unread = (chapters as? Chapters.Bound)?.chapters.orEmpty().asReversed().filter { !it.read }
    return if (limit == null) unread else unread.take(limit)
}

/** The queue request for [row], titled [title] when the tracker names one. */
fun downloadRequest(chapters: Chapters?, row: ChapterRow, title: String): DownloadRequest? {
    val binding = (chapters as? Chapters.Bound)?.binding ?: return null
    return DownloadRequest(
        DownloadKey(binding, row.key),
        title.ifEmpty { binding.title },
        row.name,
        row.number,
        row.scanlator,
        row.uploaded,
    )
}

/** [chapters] with [saved]'s page on its chapter while that is the [nextChapter]. */
fun resumedChapters(chapters: Chapters?, saved: SavedPage?): Chapters? {
    if (chapters !is Chapters.Bound || saved == null) return chapters
    val next = nextChapter(chapters) ?: return chapters
    if (next.key != saved.chapterUrl) return chapters
    return chapters.copy(
        chapters = chapters.chapters.map { if (it === next) it.copy(page = saved.page) else it }
    )
}

/** [chapters] with each chapter's upload day as of [now]. */
fun datedChapters(chapters: Chapters?, now: Instant, zone: ZoneId, locale: Locale): Chapters? =
    if (chapters !is Chapters.Bound) chapters
    else
        chapters.copy(
            chapters =
                chapters.chapters.map { row ->
                    row.copy(
                        date =
                            row.uploaded
                                .takeIf { it > 0 }
                                ?.let {
                                    formatRecentDay(Instant.ofEpochMilli(it), now, zone, locale)
                                }
                    )
                }
        )

/** The scanlators [chapters] name, alphabetically; none unless bound. */
fun scanlators(chapters: Chapters?, excluded: Set<String>): List<Scanlator> =
    (chapters as? Chapters.Bound)
        ?.chapters
        .orEmpty()
        .mapNotNull { it.scanlator?.ifEmpty { null } }
        .distinct()
        .sortedWith(String.CASE_INSENSITIVE_ORDER)
        .map { Scanlator(it, it !in excluded) }

/** [chapters] without those of an [excluded] scanlator; a chapter naming none always shows. */
fun shownChapters(chapters: Chapters?, excluded: Set<String>): Chapters? {
    if (chapters !is Chapters.Bound || excluded.isEmpty()) return chapters
    val shown = chapters.chapters.filter { it.scanlator == null || it.scanlator !in excluded }
    return chapters.copy(
        chapters = shown,
        note = chapters.note ?: "Every chapter is filtered out.".takeIf { shown.isEmpty() },
    )
}

fun pickingChapters(candidates: List<Candidate>, cancel: Boolean) =
    Chapters.Picking(
        note =
            when {
                candidates.isEmpty() -> "No source has this title."
                cancel -> "Pick the title on another source."
                else -> "No source matched this title. Pick it below."
            },
        candidates = candidates.map(::pick),
        cancel = cancel,
    )

fun boundChapters(chapters: List<SChapter>, changeable: Boolean, binding: Binding? = null) =
    Chapters.Bound(
        chapters = withoutOutdatedParts(chapters).map(::chapterRow),
        changeable = changeable,
        note = "No chapters yet.".takeIf { chapters.isEmpty() },
        binding = binding,
    )

fun pick(candidate: Candidate) =
    Pick(pickKey(candidate), candidate.sourceName, candidate.manga.title)

fun pickKey(candidate: Candidate) = "${candidate.source}-${candidate.manga.url}"

/** What the backend says of the title beyond its name and cover. */
sealed interface About {
    data object Loading : About

    data object Failed : About

    data class Loaded(
        /** Empty when the backend names none. */
        val authors: String,
        /** The publication status, as "Ongoing". */
        val publication: String?,
        /** The year publication started. */
        val year: String?,
        val rating: String?,
        val summary: String,
        val tags: List<String>,
    ) : About
}

fun titleState(
    backend: String,
    media: Media?,
    entry: ListEntry?,
    details: MediaDetails?,
    loadFailed: Boolean,
    saveFailed: Change?,
    colorsReady: Boolean,
    seed: Int?,
): TitleState =
    TitleState(
        title = details?.media?.title?.ifEmpty { null } ?: media?.title.orEmpty(),
        cover = details?.media?.cover?.ifEmpty { null } ?: media?.cover.orEmpty(),
        status = entry?.let { e -> LIBRARY_STATUSES.first { it.status == e.status } },
        rating =
            entry?.let {
                val score = it.score ?: 0.0
                if (score > 0) Rating(score, score.toString(), R.drawable.ic_star)
                else Rating(score, "Rate", R.drawable.ic_star_outline)
            },
        saveError =
            saveFailed?.let { "$backend did not save the ${it.name.lowercase()}. Try again." },
        about =
            when {
                loadFailed -> About.Failed
                details != null ->
                    About.Loaded(
                        authors = details.authors.joinToString(", "),
                        publication = PUBLICATIONS[details.publication],
                        year = details.startYear?.toString(),
                        rating = details.media.score?.toString(),
                        summary = details.description,
                        tags = shownTags(details.tags),
                    )
                else -> About.Loading
            },
        ready = colorsReady && (details != null || loadFailed),
        seed = seed,
    )

private val PUBLICATIONS =
    mapOf(
        Publication.Releasing to "Ongoing",
        Publication.Completed to "Completed",
        Publication.Hiatus to "On hiatus",
        Publication.Cancelled to "Cancelled",
        Publication.Upcoming to "Upcoming",
    )

/** Genres first, then the other tags from the most to the least relevant. Spoilers are left out. */
fun shownTags(tags: List<Tag>): List<String> =
    tags
        .filterNot { it.spoiler }
        .sortedWith(compareBy({ !it.genre }, { -(it.rank ?: -1) }))
        .map { it.name }
        .distinct()

/** The step a rating moves by on the gauge. */
const val RATING_STEP = 0.5

/** [value] on the gauge, to the nearest step from 0 to 5. */
fun snapRating(value: Float): Double = (round(value / RATING_STEP) * RATING_STEP).coerceIn(0.0, 5.0)

/** What a rating says, as "Liked it". */
fun ratingWord(score: Double): String =
    when {
        score <= 0 -> "Not rated"
        score <= 1 -> "Hated it"
        score <= 2 -> "Didn't like it"
        score <= 3 -> "It was okay"
        score <= 4 -> "Liked it"
        score < 5 -> "Really liked it"
        else -> "Loved it"
    }
