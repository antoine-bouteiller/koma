package app.koma.data

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.time.Clock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

enum class ReadingMode {
    LongStrip,
    PagedLtr,
    PagedRtl,
}

/** One opening of a title in the reader; its private writes stop at sign-out. */
@ConsistentCopyVisibility
data class ReaderSession internal constructor(val ref: MediaRef, internal val generation: Int) :
    Closeable {
    private val leases = mutableListOf<Closeable>()
    @Volatile private var closed = false

    internal val isOpen: Boolean
        get() = !closed

    @Synchronized
    internal fun hold(lease: Closeable) {
        if (closed) {
            lease.close()
            throw CancellationException("Reader closed.")
        }
        leases += lease
    }

    @Synchronized
    override fun close() {
        closed = true
        leases.forEach { it.close() }
        leases.clear()
    }
}

data class ReaderChapter(
    val source: HttpSource,
    val chapter: SChapter,
    val shownChapters: List<SChapter>,
    val binding: Binding? = null,
) {
    val downloadKey: DownloadKey?
        get() = binding?.let { DownloadKey(it, chapter.url) }
}

/** A chapter's loaded pages. Close standalone lists when their files are no longer needed. */
class ReaderPages
internal constructor(
    private val pages: List<ReaderPage>,
    private val lease: Closeable? = null,
) : AbstractList<ReaderPage>(), Closeable {
    override val size: Int
        get() = pages.size

    override fun get(index: Int): ReaderPage = pages[index]

    override fun close() {
        lease?.close()
    }
}

/** A chapter's url on its source, and the page, from 0, the user left it at. */
data class SavedPage(val chapterUrl: String, val page: Int)

class ReaderPage(
    val source: HttpSource,
    val chapterUrl: String,
    val index: Int,
    val page: Page,
    val localFile: File? = null,
) {
    val cacheKey =
        localFile?.let { "download:${it.absolutePath}" }
            ?: "source:${source.id}:" +
                when {
                    page.imageUrl != null -> "image:${page.imageUrl}"
                    page.url.isNotEmpty() -> "page:${page.url}"
                    else -> "chapter:$chapterUrl:index:$index"
                }

    override fun toString(): String = localFile?.path ?: page.imageUrl ?: page.url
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
    private val downloads: DownloadRepository? = null,
) {
    suspend fun open(ref: MediaRef, chapterUrl: String): ReaderChapter {
        val binding = sources.binding(ref).first() ?: throw IOException("No bound source.")
        val source = sources.source(binding.source) ?: throw IOException("Source unavailable.")
        val chapters = sources.chapters(binding) ?: throw IOException("Chapters unavailable.")
        val shown = store.read { shownChapters(canonical(ref), chapters) }
        val chapter =
            shown.firstOrNull { it.url == chapterUrl } ?: throw IOException("Chapter unavailable.")
        return ReaderChapter(source, chapter, shown, binding)
    }

    /** With a session, local pages are held until that reader closes. */
    suspend fun pages(chapter: ReaderChapter, session: ReaderSession? = null): ReaderPages {
        val local = chapter.downloadKey?.let { downloads?.localPages(it) }
        if (local != null) {
            session?.hold(local)
            return ReaderPages(
                local.pages.mapIndexed { index, file ->
                    ReaderPage(chapter.source, chapter.chapter.url, index, Page(index), file)
                },
                local.takeIf { session == null },
            )
        }
        return ReaderPages(
            chapter.source.getPageList(chapter.chapter).mapIndexed { index, page ->
                ReaderPage(chapter.source, chapter.chapter.url, index, page)
            }
        )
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
    suspend fun finish(session: ReaderSession, chapter: ReaderChapter) =
        finish(session, chapter, recordedWhileOpen = session.isOpen)

    internal suspend fun finish(
        session: ReaderSession,
        chapter: ReaderChapter,
        recordedWhileOpen: Boolean,
    ) {
        val progress = chapterNumber(chapter.chapter.chapter_number)
        val binding = chapter.binding
        val downloads = downloads
        if (binding == null || downloads == null) {
            if (progress != null) library.queueProgress(session.ref, progress, session.generation)
            return
        }
        val key = DownloadKey(binding, chapter.chapter.url)
        var removed: String? = null
        var added = false
        library.queueProgress(session.ref, progress, session.generation) { target ->
            if (!recordedWhileOpen || !isCurrentBinding(target, binding)) return@queueProgress
            val settings = downloadSettings()
            if (settings.autoDeleteOnRead) {
                removed = downloads.removeDownloadedInTransaction(this, key)
            }
            settings.autoDownloadNext?.let { count ->
                val updatedProgress = storedProgress(target)
                val requests =
                    shownChapters(target, storedChapters(binding))
                        .asReversed()
                        .asSequence()
                        .dropWhile { it.url != key.chapterUrl }
                        .drop(1)
                        .filter {
                            !isChapterRead(chapterNumber(it.chapter_number), updatedProgress)
                        }
                        .take(count)
                        .map { DownloadRequest(binding, it) }
                        .toList()
                added = downloads.enqueueInTransaction(this, requests)
            }
        }
        removed?.let { downloads.discardRemovedCopy(it) }
        if (added) downloads.requestWork()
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

    /** The saved mode, else the backend's layout and direction. Use only stored data offline. */
    suspend fun mode(ref: MediaRef, offline: Boolean = false): ReadingMode {
        val chosen = store.read {
            val target = canonical(ref)
            readerQueries.mode(target.backend.name, target.id).executeAsOneOrNull()
        }
        ReadingMode.entries
            .find { it.name == chosen }
            ?.let {
                return it
            }
        val title =
            if (offline) media.details(ref).first()?.media ?: media.media(ref).first()
            else media.loadDetails(ref).media
        if (title?.longStrip == true) return ReadingMode.LongStrip
        val direction =
            direction(title?.ref ?: ref, offline)
                ?: if (title?.kind == Kind.Manga) ReadingDirection.Rtl else ReadingDirection.Ltr
        return if (direction == ReadingDirection.Rtl) ReadingMode.PagedRtl else ReadingMode.PagedLtr
    }

    /** Keeps the user's choice of [mode] for [ref]. */
    suspend fun setMode(ref: MediaRef, mode: ReadingMode) {
        store.write {
            val target = canonical(ref)
            readerQueries.putMode(target.backend.name, target.id, mode.name)
        }
    }

    private suspend fun direction(ref: MediaRef, offline: Boolean): ReadingDirection? {
        val stored = store.read {
            val target = canonical(ref)
            mediaQueries.direction(target.backend.name, target.id).executeAsOneOrNull()?.direction
        }
        if (stored != null) {
            if (stored == "Unknown") return null
            ReadingDirection.entries
                .find { it.name == stored }
                ?.let {
                    return it
                }
        }
        if (offline) return null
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
