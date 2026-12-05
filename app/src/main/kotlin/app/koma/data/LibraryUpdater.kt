package app.koma.data

import eu.kanade.tachiyomi.source.model.SChapter
import java.time.Clock
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

private val FOLLOWED = setOf(ListStatus.Reading, ListStatus.Rereading)
private const val CHAPTERS_UPDATED = "chapters_updated_at"

/** What a library update is doing. */
sealed interface UpdateStep {
    /** Syncing the library and the newer reads with the backend. */
    data object Sync : UpdateStep
}

/** The library title a chapter update is on: the [position]th of [total], counted from 1. */
data class ChapterUpdate(val title: String, val position: Int, val total: Int) : UpdateStep

/** The chapters an update found on [title], by their source's names, in its order. */
data class FoundChapters(val title: String, val chapters: List<String>)

/** The titles no source bound and the chapters eligible for a new notification. */
data class UpdateReport(val unmatched: List<String>, val found: List<FoundChapters>)

/**
 * Brings the chapters of the stored library's titles up to date: a followed title's on every
 * update, any other's until some are stored. A title not bound yet is bound without a prompt.
 */
class LibraryUpdater(
    private val store: Store,
    private val library: LibraryRepository,
    private val history: HistoryRepository,
    private val media: MediaRepository,
    private val sources: SourceRepository,
    private val clock: Clock,
) {
    private val _syncing = MutableStateFlow(false)
    private val _syncFailed = MutableStateFlow(false)

    /** Whether [sync] runs. */
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    /** Whether the last [sync] failed to sync the library. */
    val syncFailed: StateFlow<Boolean> = _syncFailed.asStateFlow()

    /** When [updateChapters] last went through the library; null before the first time. */
    val lastUpdated: Flow<Instant?> =
        store.watch({ listOf(metaQueries.value(CHAPTERS_UPDATED)) }) {
            metaQueries.value(CHAPTERS_UPDATED).executeAsOneOrNull()?.toLongOrNull()?.let {
                Instant.ofEpochMilli(it)
            }
        }

    /** Syncs the library, and the newer reads beside it; answers whether the library synced. */
    suspend fun sync(): Boolean {
        _syncing.value = true
        _syncFailed.value = false
        try {
            val generation = store.generation
            failed { library.flush() }
            if (store.generation != generation) return false
            val synced = !failed { library.sync() }
            if (synced && store.generation == generation) failed { history.syncNewer() }
            if (store.generation != generation) return false
            _syncFailed.value = !synced
            return synced
        } finally {
            _syncing.value = false
        }
    }

    /**
     * Syncs the library before updating chapters. [postFound] returns whether it posted an alert.
     */
    suspend fun refresh(
        onStep: suspend (UpdateStep) -> Unit = {},
        postFound: (List<FoundChapters>) -> Boolean = { false },
    ): UpdateReport {
        onStep(UpdateStep.Sync)
        return if (sync()) updateChapters(onStep, postFound)
        else UpdateReport(emptyList(), emptyList())
    }

    /**
     * Announces each title to [onTitle] before loading its chapters, counting only the titles it
     * fetches or binds: an unfollowed title with a stored list is left out. A title whose chapters
     * fail to load is skipped.
     */
    suspend fun updateChapters(
        onTitle: suspend (ChapterUpdate) -> Unit = {},
        postFound: (List<FoundChapters>) -> Boolean = { false },
    ): UpdateReport {
        val none = UpdateReport(emptyList(), emptyList())
        val generation = store.generation
        if (sources.count == 0) return none
        val items =
            library.library.first().items.filter { it.media.kind != Kind.Novel && scanned(it) }
        val unmatched = mutableListOf<String>()
        val found = mutableListOf<Pair<Media, List<SChapter>>>()
        for ((index, item) in items.withIndex()) {
            if (generation != store.generation) return none
            onTitle(ChapterUpdate(item.media.title, index + 1, items.size))
            try {
                val chapters = update(item.media.ref, refresh = item.status in FOLLOWED, generation)
                when {
                    chapters == null -> unmatched += item.media.title
                    chapters.isNotEmpty() -> found += item.media to chapters
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
        return store.write {
            if (generation != store.generation) return@write none
            metaQueries.put(CHAPTERS_UPDATED, clock.millis().toString())
            UpdateReport(unmatched, notifyNewChapters(found, postFound))
        }
    }

    private fun KomaDatabase.notifyNewChapters(
        found: List<Pair<Media, List<SChapter>>>,
        postFound: (List<FoundChapters>) -> Boolean,
    ): List<FoundChapters> {
        val numbered = mutableSetOf<Pair<MediaRef, Double>>()
        val report = found.mapNotNull { (media, chapters) ->
            val target = canonical(media.ref)
            val progress = storedProgress(target)
            val names = chapters.mapNotNull { chapter ->
                val number = chapterNumber(chapter.chapter_number)
                val include =
                    when {
                        isChapterRead(number, progress) -> false
                        number == null -> true
                        chapterAlertQueries
                            .notified(target.backend.name, target.id, number)
                            .executeAsOneOrNull() != null -> false
                        else -> numbered.add(target to number)
                    }
                chapter.name.takeIf { include }
            }
            if (names.isEmpty()) null else FoundChapters(media.title, names)
        }
        if (report.isNotEmpty() && postFound(report)) {
            for ((target, number) in numbered) {
                chapterAlertQueries.record(target.backend.name, target.id, number)
            }
        }
        return report
    }

    /** Whether an update fetches the title's chapters, or searches a source for it. */
    private suspend fun scanned(item: LibraryItem): Boolean {
        if (item.status in FOLLOWED) return true
        val binding = sources.binding(item.media.ref).first() ?: return true
        return !sources.listed(binding)
    }

    /** The visible releases found on the title; null when no source binds it. */
    private suspend fun update(ref: MediaRef, refresh: Boolean, generation: Int): List<SChapter>? {
        val stored = sources.binding(ref).first()
        val binding = stored ?: sources.resolve(media.loadDetails(ref)) ?: return null
        if (store.generation != generation) return emptyList()
        val found =
            if (stored == null) sources.newChapters(binding, refresh, generation).orEmpty()
            else sources.newChapters(ref, binding, refresh, generation).orEmpty()
        if (found.isEmpty()) return emptyList()
        val excluded = sources.excludedScanlators(ref).first()
        val shown = withoutOutdatedParts(sources.chapters(binding).orEmpty()).map { it.url }.toSet()
        return found.filter {
            it.url in shown && (it.scanlator == null || it.scanlator !in excluded)
        }
    }
}
