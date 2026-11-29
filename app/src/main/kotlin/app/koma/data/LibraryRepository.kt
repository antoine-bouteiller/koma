package app.koma.data

import eu.kanade.tachiyomi.source.model.SChapter
import java.io.IOException
import java.time.Clock
import kotlin.math.floor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val CURSOR = "library_cursor"

/**
 * A source's chapter number; through its decimal string, so chapter 10.1f is progress 10.1. Null
 * when the source gives none.
 */
fun chapterNumber(number: Float): Double? = number.takeIf { it >= 0f }?.toString()?.toDouble()

/** Whether [progress] covers chapter [number]; a chapter without a number never is read. */
fun isChapterRead(number: Double?, progress: Double?): Boolean =
    number != null && number <= (progress ?: 0.0)

/**
 * The first of [shown], in reading order, that [progress] leaves unread; chapters without a number
 * are skipped. Reading order runs up the list.
 */
fun nextChapter(shown: List<SChapter>, progress: Double): SChapter? = shown.lastOrNull { chapter ->
    chapterNumber(chapter.chapter_number)?.let { it > progress } == true
}

/** [target]'s stored progress, or its queued progress when higher. */
internal fun KomaDatabase.storedProgress(target: MediaRef): Double =
    maxOf(
        libraryEntryQueries.entry(target.backend.name, target.id).executeAsOneOrNull()?.progress
            ?: 0.0,
        readerQueries.outbox(target.backend.name, target.id).executeAsOneOrNull() ?: 0.0,
    )

/**
 * [chapters] without each part chapter, as 126.1, that a later whole chapter outdates: sources
 * often list a hiatus notice as one. Keep in sync with the queries of `Chapter.sq`.
 */
fun withoutOutdatedParts(chapters: List<SChapter>): List<SChapter> {
    val latest =
        chapters.mapNotNull { chapterNumber(it.chapter_number) }.maxOrNull() ?: return chapters
    return chapters.filterNot { chapter ->
        val number = chapterNumber(chapter.chapter_number) ?: return@filterNot false
        number != floor(number) && floor(number) < floor(latest)
    }
}

data class LibraryItem(val media: Media, val status: ListStatus, val updatedAt: Long)

/**
 * A chapter a refetch found on [media]: its source's [url] and [name], found at [foundAt] (epoch
 * ms).
 */
data class NewChapter(val media: Media, val url: String, val name: String, val foundAt: Long)

/**
 * [synced] once the library has been read from the backend; [items] by their newest stored read,
 * then those without one by their last update.
 */
data class Library(val synced: Boolean, val items: List<LibraryItem>)

private fun KomaDatabase.apply(changes: List<ListChange>, replacements: Map<MediaRef, MediaRef>) {
    for (change in changes) {
        when (change) {
            is ListChange.Removed -> {
                if (canonical(change.ref) == change.ref && change.ref !in replacements) {
                    libraryEntryQueries.remove(change.ref.backend.name, change.ref.id)
                }
            }
            is ListChange.Upsert ->
                with(change.entry) {
                    val target = canonical(ref)
                    if (
                        target == ref ||
                            libraryEntryQueries
                                .status(target.backend.name, target.id)
                                .executeAsOneOrNull() == null
                    ) {
                        libraryEntryQueries.upsert(
                            target.backend.name,
                            target.id,
                            status.name,
                            progress,
                            score,
                            updatedAt,
                        )
                    }
                }
        }
    }
}

private fun ListChange.ref(): MediaRef =
    when (this) {
        is ListChange.Removed -> ref
        is ListChange.Upsert -> entry.ref
    }

/** The signed-in person's library, mirrored from the backend. */
class LibraryRepository(
    private val store: Store,
    private val backend: Backend,
    private val media: MediaRepository,
    private val clock: Clock,
) {
    private val syncing = Mutex()
    private val flushingProgress = Mutex()
    private val name = backend.id.name

    val library: Flow<Library> =
        store.watch({ listOf(metaQueries.value(CURSOR), libraryEntryQueries.shelved(name)) }) {
            val synced = metaQueries.value(CURSOR).executeAsOneOrNull() != null
            val items =
                libraryEntryQueries.shelved(name).executeAsList().mapNotNull { row ->
                    val status =
                        ListStatus.entries.find { it.name == row.status } ?: return@mapNotNull null
                    val media =
                        mediaOf(
                            row.backend,
                            row.id,
                            row.title,
                            row.cover,
                            row.kind,
                            row.score,
                            row.adult,
                            row.long_strip,
                        )
                    LibraryItem(media, status, row.updated_at)
                }
            Library(synced, items)
        }

    /**
     * How many chapters each library title's screen shows unread. A title without a stored chapter
     * list, or with none unread, is missing.
     */
    val unread: Flow<Map<MediaRef, Int>> =
        store.watch({ listOf(chapterQueries.shownInLibrary(name)) }) {
            chapterQueries
                .shownInLibrary(name)
                .executeAsList()
                .filterNot {
                    isChapterRead(
                        chapterNumber(it.number.toFloat()),
                        maxOf(it.progress ?: 0.0, it.queued_progress ?: 0.0),
                    )
                }
                .groupingBy { MediaRef(backend.id, it.media_id) }
                .eachCount()
        }

    /**
     * The URL of each library title's next chapter to read, as `nextChapter` picks it among those
     * its screen shows. A title without a stored chapter list, or with none unread, is missing.
     */
    val next: Flow<Map<MediaRef, String>> =
        store.watch({ listOf(chapterQueries.shownInLibrary(name)) }) {
            chapterQueries
                .shownInLibrary(name)
                .executeAsList()
                .filter {
                    val number = chapterNumber(it.number.toFloat())
                    number != null &&
                        !isChapterRead(number, maxOf(it.progress ?: 0.0, it.queued_progress ?: 0.0))
                }
                // Rows run in list order, so the last one kept per title comes first in reading
                // order.
                .associate { MediaRef(backend.id, it.media_id) to it.url }
        }

    /** The media no source bound on its last search. */
    val unmatched: Flow<Set<MediaRef>> =
        store.watch({ listOf(bindingQueries.unmatched(name)) }) {
            bindingQueries.unmatched(name).executeAsList().map { MediaRef(backend.id, it) }.toSet()
        }

    /**
     * The chapters found on library titles that their screens show: newest found first, each
     * title's in its source's order.
     */
    val newChapters: Flow<List<NewChapter>> =
        store.watch({ listOf(chapterQueries.updates(name)) }) {
            chapterQueries.updates(name).executeAsList().map {
                NewChapter(
                    mediaOf(
                        it.backend,
                        it.id,
                        it.title,
                        it.cover,
                        it.kind,
                        it.score,
                        it.adult,
                        it.long_strip,
                    ),
                    it.url,
                    it.name,
                    it.found_at,
                )
            }
        }

    /** Whether the library has been read from the backend. */
    fun synced(): Boolean = store.meta(CURSOR) != null

    /** Null when the stored library does not hold [ref]. */
    fun entry(ref: MediaRef): Flow<ListEntry?> =
        store.watch({
            listOf(
                libraryEntryQueries.entry(ref.backend.name, ref.id),
                mediaReplacementQueries.survivor(ref.backend.name, ref.id),
            )
        }) {
            val target = canonical(ref)
            val row =
                libraryEntryQueries.entry(target.backend.name, target.id).executeAsOneOrNull()
                    ?: return@watch null
            val status = ListStatus.entries.find { it.name == row.status } ?: return@watch null
            ListEntry(target, status, row.progress, row.score, row.updated_at)
        }

    fun effectiveProgress(ref: MediaRef): Flow<Double> =
        store.watch({
            listOf(
                libraryEntryQueries.entry(ref.backend.name, ref.id),
                readerQueries.outbox(ref.backend.name, ref.id),
                mediaReplacementQueries.survivor(ref.backend.name, ref.id),
            )
        }) {
            storedProgress(canonical(ref))
        }

    suspend fun queueProgress(ref: MediaRef, progress: Double, generation: Int) {
        var queued = false
        store.write(generation) {
            if (!backend.sessions.value.signedIn) return@write
            val target = canonical(ref)
            val stored =
                libraryEntryQueries.entry(target.backend.name, target.id).executeAsOneOrNull()
            val pending = readerQueries.outbox(target.backend.name, target.id).executeAsOneOrNull()
            if (!(progress > maxOf(stored?.progress ?: 0.0, pending ?: 0.0))) return@write
            readerQueries.putOutbox(target.backend.name, target.id, progress, clock.millis())
            queued = true
        }
        if (queued && progressSession(generation)) flushProgress()
    }

    suspend fun flushProgress() {
        val generation = store.generation
        flushingProgress.withLock { flushProgress(generation) }
    }

    private suspend fun flushProgress(generation: Int) {
        if (!progressSession(generation)) return
        val rows = store.read { readerQueries.queued(name).executeAsList() }
        for (row in rows) {
            val ref = MediaRef(backend.id, row.media_id)
            val progress = row.progress
            try {
                if (!progressSession(generation)) return
                if (!store.read { hasQueuedProgress(ref, progress) }) continue
                val beforeLookup = store.read { storedStatus(ref) }
                val remote = backend.entry(ref)
                if (!progressSession(generation)) return
                if (!store.read { hasQueuedProgress(ref, progress) }) continue
                if (
                    remote != null &&
                        (remote.status == ListStatus.Completed ||
                            (remote.progress ?: 0.0) >= progress)
                ) {
                    store.write(generation) {
                        if (progressSession(generation) && hasQueuedProgress(ref, progress)) {
                            // Without the backend's entry, dropping the queued progress would show
                            // the chapters it covered unread until the next sync.
                            libraryEntryQueries.upsert(
                                name,
                                ref.id,
                                remote.status.name,
                                remote.progress,
                                remote.score,
                                remote.updatedAt,
                            )
                            readerQueries.deleteOutbox(name, ref.id, progress)
                        }
                    }
                    continue
                }
                var status =
                    if (remote?.status == ListStatus.Rereading) ListStatus.Rereading
                    else ListStatus.Reading
                val total = media.loadDetails(ref).chapters
                if (!progressSession(generation)) return
                if (!store.read { hasQueuedProgress(ref, progress) }) continue
                if (status == ListStatus.Reading && total != null && progress >= total)
                    status = ListStatus.Completed
                media.cache(listOf(ref))
                if (!progressSession(generation)) return
                if (!store.read { hasQueuedProgress(ref, progress) }) continue
                val covered = store.read {
                    val current = libraryEntryQueries.entry(name, ref.id).executeAsOneOrNull()
                    (current?.status == ListStatus.Completed.name &&
                        beforeLookup != ListStatus.Completed) ||
                        (current?.progress ?: 0.0) >= progress
                }
                if (covered) {
                    store.write(generation) {
                        if (progressSession(generation) && hasQueuedProgress(ref, progress)) {
                            readerQueries.deleteOutbox(name, ref.id, progress)
                        }
                    }
                    continue
                }
                if (remote == null) backend.addEntry(ref, status, progress = progress)
                else backend.updateEntry(ref, status, progress = progress)
                if (!progressSession(generation)) return
                store.write(generation) {
                    if (!progressSession(generation) || !hasQueuedProgress(ref, progress))
                        return@write
                    val current = libraryEntryQueries.entry(name, ref.id).executeAsOneOrNull()
                    if (current == null) {
                        libraryEntryQueries.upsert(
                            name,
                            ref.id,
                            status.name,
                            progress,
                            remote?.score,
                            clock.millis(),
                        )
                    } else {
                        libraryEntryQueries.setProgress(
                            status =
                                if (
                                    current.status == ListStatus.Completed.name &&
                                        beforeLookup != ListStatus.Completed
                                )
                                    current.status
                                else status.name,
                            progress = progress,
                            updated_at = clock.millis(),
                            backend = name,
                            media_id = ref.id,
                        )
                    }
                    readerQueries.deleteOutbox(name, ref.id, progress)
                }
            } catch (_: IOException) {}
        }
    }

    private fun progressSession(generation: Int): Boolean =
        generation == store.generation && backend.sessions.value.signedIn

    private fun KomaDatabase.hasQueuedProgress(ref: MediaRef, progress: Double): Boolean =
        canonical(ref) == ref &&
            (readerQueries.outbox(ref.backend.name, ref.id).executeAsOneOrNull() ?: 0.0) >= progress

    /** Brings the stored library up to date: a full read the first time, then only what changed. */
    suspend fun sync() {
        // Taken before waiting, so a sync queued behind a sign-out drops what it fetches.
        val generation = store.generation
        syncing.withLock { sync(generation) }
    }

    private suspend fun sync(generation: Int) {
        if (generation != store.generation) return
        var cursor = store.meta(CURSOR)
        if (cursor != null) {
            try {
                // Each page is applied with its cursor, so an interrupted sync resumes where it
                // stopped.
                var more = true
                while (more) {
                    val page = backend.changes(cursor)
                    val replacements = prepare(page.items)
                    val applied =
                        store.write(generation) {
                            apply(page.items, replacements)
                            replacements.forEach { (from, to) -> replaceMedia(from, to) }
                            metaQueries.put(CURSOR, page.cursor)
                        }
                    if (!applied) return
                    cursor = page.cursor
                    more = page.more
                }
                return
            } catch (_: ExpiredCursorException) {}
        }
        // A full read replaces the stored library only once its last page is in, so entries removed
        // meanwhile go.
        val changes = mutableListOf<ListChange>()
        var next: String? = null
        var more = true
        while (more) {
            val page = backend.changes(next)
            changes += page.items
            next = page.cursor
            more = page.more
        }
        val replacements = prepare(changes)
        store.write(generation) {
            libraryEntryQueries.clear()
            apply(changes, replacements)
            replacements.forEach { (from, to) -> replaceMedia(from, to) }
            metaQueries.put(CURSOR, next ?: "")
        }
    }

    private suspend fun prepare(changes: List<ListChange>): Map<MediaRef, MediaRef> {
        val refs = store.read {
            (libraryEntryQueries.ids(name).executeAsList().map { MediaRef(backend.id, it) } +
                    changes.map { it.ref() })
                .map { canonical(it) }
                .distinct()
        }
        val replacements = backend.replacements(refs)
        media.cache(refs.map { replacements[it] ?: it } + replacements.values)
        return replacements
    }

    /**
     * Files [ref] under [status] on the backend, then in the stored library. A refused write syncs
     * the library, so a retry adds or updates as the backend expects.
     */
    suspend fun setStatus(ref: MediaRef, status: ListStatus) {
        val generation = store.generation
        val target = store.read { canonical(ref) }
        val stored = store.read { storedStatus(target) }
        media.cache(listOf(target))
        syncIfRefused {
            if (stored == null) backend.addEntry(target, status)
            else backend.updateEntry(target, status)
        }
        val now = clock.millis()
        store.write(generation) {
            val current = canonical(target)
            if (stored == null && storedStatus(current) == null) {
                libraryEntryQueries.upsert(
                    current.backend.name,
                    current.id,
                    status.name,
                    null,
                    null,
                    now,
                )
            } else {
                libraryEntryQueries.setStatus(status.name, now, current.backend.name, current.id)
            }
        }
    }

    /**
     * Rates [ref], which the library holds, out of 5 on the backend, then in the stored library. A
     * [score] of 0 clears the rating. A refused write syncs the library.
     */
    suspend fun setScore(ref: MediaRef, score: Double) {
        val generation = store.generation
        val target = store.read { canonical(ref) }
        syncIfRefused { backend.updateEntry(target, score = score) }
        val now = clock.millis()
        store.write(generation) {
            val current = canonical(target)
            libraryEntryQueries.setScore(
                score.takeIf { it > 0 },
                now,
                current.backend.name,
                current.id,
            )
        }
    }

    private suspend fun syncIfRefused(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: IOException) {
            try {
                sync()
            } catch (_: IOException) {}
            throw e
        }
    }
}

private fun KomaDatabase.storedStatus(ref: MediaRef): ListStatus? {
    val status = libraryEntryQueries.status(ref.backend.name, ref.id).executeAsOneOrNull()
    return ListStatus.entries.find { it.name == status }
}
