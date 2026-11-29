package app.koma.data

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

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

/** A chapter's url on its source, and the page, from 0, the user left it at. */
data class SavedPage(val chapterUrl: String, val page: Int)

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

/**
 * What the reader remembers: when each title was last read, the page last shown of its next
 * chapter, and its mode.
 */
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

    /**
     * The saved page, from 0, of [chapter] while it is its title's next chapter to read, unless
     * this session ended.
     */
    fun position(session: ReaderSession, chapter: ReaderChapter): Int? =
        if (session.generation != store.generation) null
        else
            store.read {
                val target = canonical(session.ref)
                val saved =
                    titleActivityQueries.one(target.backend.name, target.id).executeAsOneOrNull()
                saved?.page?.toInt()?.takeIf {
                    saved.chapter != null &&
                        saved.chapter == boundId(target, chapter) &&
                        isNext(target, chapter)
                }
            }

    /** The page, from 0, saved on a chapter of [ref]'s bound source manga. */
    fun savedPage(ref: MediaRef): Flow<SavedPage?> =
        store.watch({
            listOf(
                titleActivityQueries.boundPosition(ref.backend.name, ref.id),
                mediaReplacementQueries.survivor(ref.backend.name, ref.id),
            )
        }) {
            val target = canonical(ref)
            val row =
                titleActivityQueries
                    .boundPosition(target.backend.name, target.id)
                    .executeAsOneOrNull()
            row?.page?.let { SavedPage(row.url, it.toInt()) }
        }

    /**
     * Keeps [page], from 0, while [chapter] is its title's next chapter to read, and counts the
     * title as read now; unless [session]'s person signed out since. Any other chapter keeps none.
     */
    suspend fun savePosition(session: ReaderSession, chapter: ReaderChapter, page: Int) {
        require(page >= 0) { "Page $page is before the first." }
        store.write(session.generation) {
            val target = canonical(session.ref)
            if (!isNext(target, chapter)) return@write
            val id = boundId(target, chapter) ?: return@write
            titleActivityQueries.ensure(target.backend.name, target.id)
            titleActivityQueries.raiseRead(clock.millis(), target.backend.name, target.id)
            titleActivityQueries.savePage(id, page.toLong(), target.backend.name, target.id)
        }
    }

    /**
     * Queues [chapter]'s number as progress. Finishing an unread chapter counts the title as read
     * now and forgets its saved page.
     */
    suspend fun finish(session: ReaderSession, chapter: ReaderChapter) {
        val progress = chapterNumber(chapter.chapter.chapter_number) ?: return
        library.queueProgress(session.ref, progress, session.generation)
    }

    private fun KomaDatabase.boundId(target: MediaRef, chapter: ReaderChapter): Long? =
        titleActivityQueries
            .boundChapter(
                target.backend.name,
                target.id,
                chapter.source.id,
                chapter.chapter.url,
            )
            .executeAsOneOrNull()

    private fun KomaDatabase.isNext(target: MediaRef, chapter: ReaderChapter): Boolean =
        nextChapter(chapter.shownChapters, storedProgress(target))?.url == chapter.chapter.url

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
        val stored = store.read {
            mediaQueries.direction(ref.backend.name, ref.id).executeAsOneOrNull()?.direction
        }
        if (stored != null) {
            if (stored == "Unknown") return null
            ReadingDirection.entries
                .find { it.name == stored }
                ?.let {
                    return it
                }
        }
        val answer =
            try {
                backend.readingDirection(ref)
            } catch (_: IOException) {
                return null
            }
        store.write {
            if (canonical(ref) == ref) {
                mediaQueries.setDirection(answer?.name ?: "Unknown", ref.backend.name, ref.id)
            }
        }
        return answer
    }
}
