package app.koma.data

import androidx.paging.PagingData
import app.koma.data.db.Pending_write
import eu.kanade.tachiyomi.source.model.SChapter
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.math.floor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
        pendingWriteQueries.one(target.backend.name, target.id).executeAsOneOrNull()?.progress
            ?: 0.0,
    )

/**
 * [chapters] without each part chapter, as 126.1, that a later whole chapter outdates: sources
 * often list a hiatus notice as one.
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

data class TitleEntry(val entry: ListEntry, val pending: Boolean)

/**
 * [synced] once the library has been read from the backend; [items] by their newest stored read,
 * then those without one by their last update.
 */
data class Library(val synced: Boolean, val items: List<LibraryItem>)

internal fun KomaDatabase.storeEntry(ref: MediaRef, entry: ListEntry?) {
    if (entry == null) libraryEntryQueries.remove(ref.backend.name, ref.id)
    else
        libraryEntryQueries.upsert(
            ref.backend.name,
            ref.id,
            entry.status.name,
            entry.progress,
            entry.score,
            entry.updatedAt,
        )
}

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
                                .entry(target.backend.name, target.id)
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
    work: CoroutineDispatcher = Dispatchers.IO,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val syncNewer: suspend () -> Unit = {},
    private val onQueued: (MediaRef) -> Unit = {},
) {
    private val syncing = Mutex()
    private val flushing = Mutex()
    private val chapters = LibraryChapters(store, backend.id, work)
    private val rejected = MutableSharedFlow<MediaRef>(extraBufferCapacity = 1)
    val rejections: SharedFlow<MediaRef> = rejected.asSharedFlow()
    val badges: Flow<Map<MediaRef, Badge>> = chapters.badges

    fun newChapters(): Flow<PagingData<NewChapter>> = chapters.newChapters()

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

    fun synced(): Boolean = store.meta(CURSOR) != null

    fun entry(ref: MediaRef): Flow<TitleEntry?> =
        store.watch({
            val target = canonical(ref)
            listOf(
                libraryEntryQueries.entry(target.backend.name, target.id),
                pendingWriteQueries.one(target.backend.name, target.id),
                mediaReplacementQueries.survivor(ref.backend.name, ref.id),
            )
        }) {
            val target = canonical(ref)
            val stored =
                libraryEntryQueries.entry(target.backend.name, target.id).executeAsOneOrNull()
            val pending =
                pendingWriteQueries.one(target.backend.name, target.id).executeAsOneOrNull()
            if (stored == null && pending == null) return@watch null
            val status =
                ListStatus.valueOf(pending?.status ?: stored?.status ?: ListStatus.Reading.name)
            val progress =
                pending?.progress?.let { maxOf(it, stored?.progress ?: 0.0) } ?: stored?.progress
            val score =
                if (pending?.score != null) pending.score.takeUnless { it == 0.0 }
                else stored?.score
            TitleEntry(
                ListEntry(
                    target,
                    status,
                    progress,
                    score,
                    stored?.updated_at ?: pending!!.queued_at,
                ),
                pending != null,
            )
        }

    suspend fun setStatus(ref: MediaRef, status: ListStatus) = queue(ref, status = status)

    suspend fun setScore(ref: MediaRef, score: Double) = queue(ref, score = score)

    suspend fun queueProgress(ref: MediaRef, progress: Double, generation: Int) {
        queue(ref, progress = progress, generation = generation)
    }

    /** A reader finish may do local work even when it does not advance tracker progress. */
    internal suspend fun queueProgress(
        ref: MediaRef,
        progress: Double?,
        generation: Int,
        afterProgress: KomaDatabase.(MediaRef) -> Unit,
    ) {
        queue(ref, progress = progress, generation = generation, afterProgress = afterProgress)
    }

    private suspend fun queue(
        ref: MediaRef,
        status: ListStatus? = null,
        score: Double? = null,
        progress: Double? = null,
        generation: Int = store.generation,
        afterProgress: (KomaDatabase.(MediaRef) -> Unit)? = null,
    ) {
        val queued = store.write {
            if (!active(generation)) return@write null
            val target = canonical(ref)
            val before = storedProgress(target)
            if (status == null && score == null && (progress == null || progress <= before)) {
                afterProgress?.invoke(this, target)
                return@write null
            }
            val old = pendingWriteQueries.one(target.backend.name, target.id).executeAsOneOrNull()
            val now = clock.millis()
            pendingWriteQueries.put(
                target.backend.name,
                target.id,
                status?.name ?: old?.status,
                progress ?: old?.progress,
                score ?: old?.score,
                (old?.revision ?: 0) + 1,
                old?.queued_at ?: now,
            )
            if (progress != null) recordLocalRead(target, before, progress, now)
            afterProgress?.invoke(this, target)
            target
        }
        if (queued != null) onQueued(queued)
    }

    private fun KomaDatabase.recordLocalRead(
        ref: MediaRef,
        before: Double,
        progress: Double,
        now: Long,
    ) {
        val backend = ref.backend.name
        val day = Instant.ofEpochMilli(now).atZone(zone()).toLocalDate().toString()
        val id = "local:${ref.id}:$day"
        val run = historyRowQueries.localRun(backend, id).executeAsOneOrNull()
        historyRowQueries.put(
            backend,
            id,
            ref.id,
            day,
            now,
            run?.oldest_at ?: now,
            if (run == null) before else run.from_chapter,
            progress,
            1,
        )
        titleActivityQueries.ensure(backend, ref.id)
        titleActivityQueries.raiseRead(now, backend, ref.id)
        titleActivityQueries.clearPage(backend, ref.id)
    }

    suspend fun flush(only: MediaRef? = null) {
        val generation = store.generation
        flushing.withLock {
            while (active(generation)) {
                val snapshot =
                    store.read {
                        if (only == null) pendingWriteQueries.next(name).executeAsOneOrNull()
                        else {
                            val target = canonical(only)
                            pendingWriteQueries.one(name, target.id).executeAsOneOrNull()
                        }
                    } ?: return
                try {
                    flush(snapshot, generation)
                } catch (_: SignedOutException) {
                    return
                }
            }
        }
    }

    private suspend fun flush(snapshot: Pending_write, generation: Int) {
        val ref = MediaRef(backend.id, snapshot.media_id)
        val remote = backend.entry(ref)
        val progress =
            snapshot.progress?.takeUnless { remote != null && (remote.progress ?: 0.0) >= it }
        var status = snapshot.status?.let(ListStatus::valueOf)
        val droppedProgress = snapshot.progress.takeIf { progress == null }
        if (progress == null && status == null && (snapshot.score == null || remote == null)) {
            confirm(ref, snapshot, generation, remote, droppedProgress)
            return
        }
        if (progress != null && status == null && remote?.status != ListStatus.Completed) {
            val details = media.loadDetails(ref)
            // A running series' total is only its latest chapter so far.
            val total = details.chapters.takeIf { details.publication == Publication.Completed }
            status =
                when (remote?.status) {
                    ListStatus.Rereading -> ListStatus.Rereading
                    else ->
                        if (total != null && progress >= total) ListStatus.Completed
                        else ListStatus.Reading
                }
        }
        if (!active(generation) || store.read { canonical(ref) } != ref) return
        try {
            if (remote == null)
                backend.addEntry(ref, checkNotNull(status), progress, snapshot.score)
            else backend.updateEntry(ref, status, progress, snapshot.score)
        } catch (_: RejectedWriteException) {
            if (!active(generation)) return
            val fresh =
                try {
                    Result.success(backend.entry(ref))
                } catch (e: SignedOutException) {
                    throw e
                } catch (e: IOException) {
                    Result.failure(e)
                }
            val applied = store.write {
                if (!active(generation) || canonical(ref) != ref) return@write false
                fresh.onSuccess { storeEntry(ref, it) }
                discardRefusal(snapshot)
                true
            }
            if (applied) rejected.emit(ref)
            fresh.getOrThrow()
            return
        }
        if (!active(generation)) return
        val confirmed = backend.entry(ref)
        if (
            confirm(ref, snapshot, generation, confirmed, droppedProgress) &&
                progress != null &&
                active(generation)
        ) {
            syncNewer()
        }
    }

    private suspend fun confirm(
        ref: MediaRef,
        snapshot: Pending_write,
        generation: Int,
        entry: ListEntry?,
        droppedProgress: Double?,
    ): Boolean = store.write {
        if (!active(generation) || canonical(ref) != ref) return@write false
        storeEntry(ref, entry)
        discard(snapshot, droppedProgress)
        true
    }

    private fun KomaDatabase.discard(snapshot: Pending_write, droppedProgress: Double?) {
        pendingWriteQueries.remove(snapshot.backend, snapshot.media_id, snapshot.revision)
        if (droppedProgress != null)
            historyRowQueries.dropLocal(snapshot.backend, snapshot.media_id, droppedProgress)
    }

    private fun KomaDatabase.discardRefusal(snapshot: Pending_write) {
        val current =
            pendingWriteQueries.one(snapshot.backend, snapshot.media_id).executeAsOneOrNull()
                ?: return
        val status = current.status.takeUnless { it == snapshot.status }
        val progress = current.progress.takeUnless { it == snapshot.progress }
        val score = current.score.takeUnless { it == snapshot.score }
        if (status == null && progress == null && score == null) {
            pendingWriteQueries.remove(current.backend, current.media_id, current.revision)
        } else {
            pendingWriteQueries.put(
                current.backend,
                current.media_id,
                status,
                progress,
                score,
                current.revision + 1,
                current.queued_at,
            )
        }
        snapshot.progress?.let {
            historyRowQueries.dropLocal(snapshot.backend, snapshot.media_id, it)
        }
    }

    private fun active(generation: Int): Boolean =
        generation == store.generation && backend.sessions.value.signedIn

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
}
