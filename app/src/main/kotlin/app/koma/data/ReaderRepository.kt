package app.koma.data

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString

internal fun directionKey(ref: MediaRef) = "reading_direction:${ref.backend.name}:${ref.id}"

enum class ReadingMode {
    LongStrip,
    PagedLtr,
    PagedRtl,
}

/** One opening of a title in the reader; its private writes stop at sign-out. */
@ConsistentCopyVisibility
data class ReaderSession internal constructor(val ref: MediaRef, internal val generation: Int)

data class ReaderChapter(
    val source: HttpSource,
    val chapter: SChapter,
    val shownChapters: List<SChapter>,
)

class ReaderPage(val source: HttpSource, val chapterUrl: String, val index: Int, val page: Page) {
    val cacheKey =
        "source:${source.id}:" +
            when {
                page.imageUrl != null -> "image:${page.imageUrl}"
                page.url.isNotEmpty() -> "page:${page.url}"
                else -> "chapter:$chapterUrl:index:$index"
            }

    override fun toString(): String = page.imageUrl ?: page.url
}

/** What the reader remembers: the page last shown of each chapter, and each title's mode. */
class ReaderRepository(
    private val store: Store,
    private val backend: Backend,
    private val media: MediaRepository,
    private val clock: Clock,
    private val library: LibraryRepository,
    private val sources: SourceRepository,
) {
    suspend fun open(ref: MediaRef, chapterUrl: String): ReaderChapter {
        val binding = sources.binding(ref).first() ?: throw IOException("No bound source.")
        val source = sources.source(binding.source) ?: throw IOException("Source unavailable.")
        val chapters = sources.chapters(binding) ?: throw IOException("Chapters unavailable.")
        val excluded = sources.excludedScanlators(ref).first()
        val shown =
            withoutOutdatedParts(chapters).filter {
                it.scanlator == null || it.scanlator !in excluded
            }
        val chapter =
            shown.firstOrNull { it.url == chapterUrl } ?: throw IOException("Chapter unavailable.")
        return ReaderChapter(source, chapter, shown)
    }

    suspend fun pages(chapter: ReaderChapter): List<ReaderPage> =
        chapter.source.getPageList(chapter.chapter).mapIndexed { index, page ->
            ReaderPage(chapter.source, chapter.chapter.url, index, page)
        }

    fun begin(ref: MediaRef): ReaderSession = ReaderSession(ref, store.generation)

    /** The saved page, from 0, unless this session ended. */
    fun position(session: ReaderSession, source: Long, chapterUrl: String): Int? =
        if (session.generation != store.generation) null
        else
            store.read {
                readerQueries.position(source, chapterUrl).executeAsOneOrNull()?.toInt()
            }

    /** Keeps [page], from 0, unless [session]'s person signed out since. */
    suspend fun savePosition(session: ReaderSession, source: Long, chapterUrl: String, page: Int) {
        require(page >= 0) { "Page $page is before the first." }
        store.write(session.generation) {
            readerQueries.putPosition(source, chapterUrl, page.toLong())
        }
    }

    /** Forgets [chapterUrl]'s page, unless [session]'s person signed out since. */
    suspend fun clearPosition(session: ReaderSession, source: Long, chapterUrl: String) {
        store.write(session.generation) { readerQueries.clearPosition(source, chapterUrl) }
    }

    suspend fun finish(session: ReaderSession, source: Long, chapterUrl: String, number: Float) {
        clearPosition(session, source, chapterUrl)
        val progress = chapterNumber(number) ?: return
        library.queueProgress(session.ref, progress, session.generation)
    }

    /** The saved mode, else the backend's layout and direction. */
    suspend fun mode(ref: MediaRef): ReadingMode {
        val chosen = store.read {
            val target = canonical(ref)
            readerQueries.mode(target.backend.name, target.id).executeAsOneOrNull()
        }
        ReadingMode.entries
            .find { it.name == chosen }
            ?.let {
                return it
            }
        val details = media.loadDetails(ref)
        if (details.media.longStrip) return ReadingMode.LongStrip
        val direction =
            direction(details.media.ref)
                ?: if (details.media.kind == Kind.Manga) ReadingDirection.Rtl
                else ReadingDirection.Ltr
        return if (direction == ReadingDirection.Rtl) ReadingMode.PagedRtl else ReadingMode.PagedLtr
    }

    /** Keeps the user's choice of [mode] for [ref]. */
    suspend fun setMode(ref: MediaRef, mode: ReadingMode) {
        store.write {
            val target = canonical(ref)
            readerQueries.putMode(target.backend.name, target.id, mode.name)
        }
    }

    private suspend fun direction(ref: MediaRef): ReadingDirection? {
        val stored = store.read { cacheQueries.one(directionKey(ref)).executeAsOneOrNull() }
        if (stored != null) {
            try {
                return json.decodeFromString<ReadingDirection?>(stored.json)
            } catch (_: IllegalArgumentException) {}
        }
        val answer =
            try {
                backend.readingDirection(ref)
            } catch (_: IOException) {
                return null
            }
        store.write {
            if (canonical(ref) == ref) {
                cacheQueries.put(directionKey(ref), json.encodeToString(answer), clock.millis())
            }
        }
        return answer
    }
}
